// Headphone scene on Steam Audio (Valve, Apache-2.0): measured-HRTF binaural voices with bilinear interpolation,
// a physically simulated room (ray-traced reflections of a 5.2 x 4.4 x 2.8 m box: walls, wooden floor, ceiling),
// convolved as first-order ambisonics and decoded binaurally, and Steam Audio's virtual 5.1 loudspeakers for the
// background bed. Geometry is shared; each renderer owns its place simulations and mutable convolution histories.
//
// Each renderer works in frames of FRAME samples and returns exactly as many samples as it gets (fixed latency of
// FRAME samples), so PCM sizes, pauses and highlighting stay what the caller expects.
#include "spatial.h"
#include <math.h>
#include <pthread.h>
#include <stdlib.h>
#include <string.h>

#define FRAME 256
#define IR_SECONDS 0.8f
#define ORDER 1
#define AMBI 4
#define STAGE_METERS 1.5f


static IPLContext ctx = NULL;
static pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;

// Steam Audio's convolution effect takes the simulated IR over by swapping buffers: one IR feeds exactly one effect.
// Every renderer owns its effects AND their source/IR objects, including when another renderer has the same place.
typedef struct Place {
    int key;
    int kind;
    struct World* world;   // where an unused place returns (worlds live as long as the process)
    IPLSource source;
    IPLReflectionEffectParams refl;
    IPLReflectionEffect effect;
    pthread_mutex_t mu;
    struct Place* next;
} Place;

typedef struct World {
    int rate;
    int kind;
    IPLHRTF hrtf;
    IPLScene scene;
    IPLStaticMesh mesh;
    IPLSimulator sim;
    struct Place* spare;   // simulated places no renderer uses now, their histories cleared
    struct World* next;
} World;

static World* worlds = NULL;

static IPLVector3 v3(float x, float y, float z) { IPLVector3 v = {x, y, z}; return v; }
static const float EAR = 1.2f;
static IPLCoordinateSpace3 listener_space(void);
static IPLCoordinateSpace3 listener_space(void) {
    IPLCoordinateSpace3 s;
    s.right = v3(1, 0, 0); s.up = v3(0, 1, 0); s.ahead = v3(0, 0, -1); s.origin = v3(0, EAR, 0);
    return s;
}
// 0 degrees is ahead (-Z), positive angles to the right (+X).
static IPLVector3 direction(float degrees) {
    float a = degrees * (float) M_PI / 180.f;
    return v3(sinf(a), 0, -cosf(a));
}
// With elevation (degrees above the ears): a speaker who stands up sounds higher, one who sits down lower.
static IPLVector3 direction3(float degrees, float elevation) {
    float a = degrees * (float) M_PI / 180.f, e = elevation * (float) M_PI / 180.f;
    return v3(sinf(a) * cosf(e), sinf(e), -cosf(a) * cosf(e));
}

static int ensure_context(void) {
    if (ctx) return 1;
    IPLContextSettings s;
    memset(&s, 0, sizeof(s));
    s.version = STEAMAUDIO_VERSION;
    s.simdLevel = IPL_SIMDLEVEL_AVX2;   // highest the CPU has (NEON on ARM)
    return iplContextCreate(&s, &ctx) == IPL_STATUS_SUCCESS;
}

// Spaces of the scene (the book's acoustics): box size, listener-relative walls, absorption (low/mid/high),
// scattering and the length of the simulated response. Index = kind passed from Kotlin (SteamAudio.KINDS).
typedef struct Space { float x0, x1, h, z0, z1; float wall[3], floor[3], ceil[3]; float scatter, ir; } Space;
static const Space SPACES[] = {
    /* room       */ {-2.4f, 2.8f, 2.8f, -2.4f, 2.0f, {0.14f, 0.22f, 0.32f}, {0.15f, 0.30f, 0.42f}, {0.10f, 0.16f, 0.24f}, 0.45f, 0.8f},
    /* large_room */ {-3.8f, 4.2f, 3.2f, -3.6f, 3.4f, {0.12f, 0.18f, 0.26f}, {0.12f, 0.22f, 0.30f}, {0.10f, 0.14f, 0.20f}, 0.45f, 1.0f},
    /* hall       */ {-7.5f, 8.5f, 7.0f, -6.0f, 6.5f, {0.05f, 0.07f, 0.10f}, {0.08f, 0.10f, 0.14f}, {0.06f, 0.08f, 0.12f}, 0.50f, 1.4f},
    /* bathroom   */ {-1.0f, 1.2f, 2.5f, -1.1f, 0.9f, {0.02f, 0.03f, 0.05f}, {0.02f, 0.03f, 0.05f}, {0.03f, 0.05f, 0.08f}, 0.20f, 0.6f},
    /* vehicle    */ {-1.0f, 1.2f, 1.9f, -2.2f, 3.0f, {0.35f, 0.55f, 0.70f}, {0.40f, 0.60f, 0.70f}, {0.35f, 0.55f, 0.65f}, 0.60f, 0.3f},
    /* car        */ {-0.7f, 0.8f, 1.5f, -0.9f, 1.2f, {0.40f, 0.60f, 0.75f}, {0.45f, 0.65f, 0.75f}, {0.40f, 0.60f, 0.70f}, 0.60f, 0.25f},
    /* stairwell  */ {-1.5f, 1.6f, 12.f, -1.6f, 1.5f, {0.03f, 0.04f, 0.06f}, {0.03f, 0.04f, 0.06f}, {0.03f, 0.04f, 0.06f}, 0.30f, 1.2f},
    /* corridor   */ {-1.0f, 1.1f, 2.8f, -10.f, 8.0f, {0.08f, 0.12f, 0.16f}, {0.08f, 0.12f, 0.16f}, {0.08f, 0.12f, 0.16f}, 0.35f, 1.0f},
    /* cave       */ {-5.0f, 6.0f, 5.0f, -6.0f, 5.0f, {0.03f, 0.05f, 0.08f}, {0.04f, 0.06f, 0.09f}, {0.03f, 0.05f, 0.08f}, 0.70f, 1.4f},
    /* tunnel     */ {-1.6f, 1.7f, 3.2f, -30.f, 25.f, {0.02f, 0.03f, 0.05f}, {0.03f, 0.04f, 0.06f}, {0.02f, 0.03f, 0.05f}, 0.30f, 1.4f},
};
#define NUM_SPACES ((int) (sizeof(SPACES) / sizeof(SPACES[0])))
static const Space* space_of(int kind) { return &SPACES[kind >= 0 && kind < NUM_SPACES ? kind : 0]; }

static IPLScene make_room(const Space* sp, IPLStaticMesh* meshOut) {
    IPLSceneSettings ss;
    memset(&ss, 0, sizeof(ss));
    ss.type = IPL_SCENETYPE_DEFAULT;
    IPLScene scene = NULL;
    if (iplSceneCreate(ctx, &ss, &scene) != IPL_STATUS_SUCCESS) return NULL;
    // Slightly off-centre listener: no symmetric flutter between parallel walls.
    const float x0 = sp->x0, x1 = sp->x1, y0 = 0.f, y1 = sp->h, z0 = sp->z0, z1 = sp->z1;
    IPLVector3 v[8] = {v3(x0, y0, z0), v3(x1, y0, z0), v3(x1, y0, z1), v3(x0, y0, z1),
                       v3(x0, y1, z0), v3(x1, y1, z0), v3(x1, y1, z1), v3(x0, y1, z1)};
    // Inward-facing triangles: floor, ceiling, front, back, left, right.
    IPLTriangle t[12] = {{{0, 3, 2}}, {{0, 2, 1}}, {{4, 6, 7}}, {{4, 5, 6}}, {{0, 1, 5}}, {{0, 5, 4}},
                         {{3, 6, 2}}, {{3, 7, 6}}, {{0, 4, 7}}, {{0, 7, 3}}, {{1, 2, 6}}, {{1, 6, 5}}};
    IPLint32 mat[12] = {1, 1, 2, 2, 0, 0, 0, 0, 0, 0, 0, 0};
    IPLMaterial m[3] = {
        {{sp->wall[0], sp->wall[1], sp->wall[2]}, sp->scatter, {0.1f, 0.05f, 0.03f}},
        {{sp->floor[0], sp->floor[1], sp->floor[2]}, sp->scatter, {0.1f, 0.05f, 0.03f}},
        {{sp->ceil[0], sp->ceil[1], sp->ceil[2]}, sp->scatter, {0.1f, 0.05f, 0.03f}}};
    IPLStaticMeshSettings ms;
    memset(&ms, 0, sizeof(ms));
    ms.numVertices = 8; ms.numTriangles = 12; ms.numMaterials = 3;
    ms.vertices = v; ms.triangles = t; ms.materialIndices = mat; ms.materials = m;
    if (iplStaticMeshCreate(scene, &ms, meshOut) != IPL_STATUS_SUCCESS) { iplSceneRelease(&scene); return NULL; }
    iplStaticMeshAdd(*meshOut, scene);
    iplSceneCommit(scene);
    return scene;
}

// The listener's «head»: Steam Audio's own HRTF or a measured one (SOFA: Neumann KU100, SADIE II people), chosen in the
// settings. Every head is level-matched on load: its average over the front, the sides and the back equals the dry
// author, so changing the head never changes how loud the characters are.
static char hrtfPath[512] = "";
typedef struct Head { int rate; char path[512]; IPLHRTF hrtf; float gain; struct Head* next; } Head;
static Head* heads = NULL;

static float head_gain(IPLHRTF h, int rate) {
    IPLAudioSettings as = {rate, FRAME};
    IPLBinauralEffectSettings bs = {h};
    IPLBinauralEffect b = NULL;
    IPLAudioBuffer in, out;
    if (iplBinauralEffectCreate(ctx, &as, &bs, &b) != IPL_STATUS_SUCCESS) return 1.48f;
    iplAudioBufferAllocate(ctx, 1, FRAME, &in); iplAudioBufferAllocate(ctx, 2, FRAME, &out);
    const float angles[] = {0.f, 45.f, -45.f, 90.f, -90.f, 135.f, -135.f};
    double ein = 0, eout = 0;
    unsigned seed = 7;
    float lp = 0, hp = 0, shL = 0, shR = 0;
    float alpha = 1.f - expf(-2.f * (float)M_PI * 1800.f / rate);
    float low = 1.f - expf(-2.f * (float)M_PI * 100.f / rate);
    float shelf = 1.f - expf(-2.f * (float)M_PI * 3000.f / rate);
    for (int k = 0; k < 7; k++) for (int f = 0; f < 40; f++) {
        for (int i = 0; i < FRAME; i++) {
            seed = seed * 1664525u + 1013904223u;
            float x = ((seed >> 9) / 4194304.f - 1.f) * 0.1f;
            lp += alpha * (x - lp); hp += low * (lp - hp); in.data[0][i] = lp - hp;
        }
        IPLBinauralEffectParams p;
        memset(&p, 0, sizeof(p));
        p.direction = direction(angles[k]); p.interpolation = IPL_HRTFINTERPOLATION_BILINEAR; p.spatialBlend = 0.8f; p.hrtf = h;
        iplBinauralEffectApply(b, &p, &in, &out);
        for (int i = 0; i < FRAME; i++) {
            float a = out.data[0][i], b = out.data[1][i];
            shL += shelf * (a - shL); shR += shelf * (b - shR);
            float c = cosf(angles[k] * (float)M_PI / 180.f), cue = c > 0 ? 0.41f * c : 0.37f * c;
            a += cue * (a - shL); b += cue * (b - shR);
            if (f < 4) continue;
            ein += in.data[0][i] * in.data[0][i];
            eout += 0.5 * (a * a + b * b);
        }
    }
    iplAudioBufferFree(ctx, &in); iplAudioBufferFree(ctx, &out); iplBinauralEffectRelease(&b);
    float g = (float) sqrt(ein / (eout > 1e-12 ? eout : 1e-12));
    return fmaxf(0.5f, fminf(4.f, g));
}

/** The current head at [rate] (created and level-matched once). Call with [lock] held. */
static Head* head_for(int rate) {
    for (Head* h = heads; h; h = h->next) if (h->rate == rate && strcmp(h->path, hrtfPath) == 0) return h;
    IPLAudioSettings as = {rate, FRAME};
    IPLHRTFSettings hs;
    memset(&hs, 0, sizeof(hs));
    hs.volume = 1.f; hs.normType = IPL_HRTFNORMTYPE_NONE;
    if (hrtfPath[0]) { hs.type = IPL_HRTFTYPE_SOFA; hs.sofaFileName = hrtfPath; } else hs.type = IPL_HRTFTYPE_DEFAULT;
    IPLHRTF h = NULL;
    int fellBack = 0;
    if (iplHRTFCreate(ctx, &as, &hs, &h) != IPL_STATUS_SUCCESS) {
        // A broken or missing file: Steam Audio's own head.
        if (!hrtfPath[0]) return NULL;
        for (Head* d = heads; d; d = d->next) if (d->rate == rate && d->path[0] == 0) return d;
        hs.type = IPL_HRTFTYPE_DEFAULT; hs.sofaFileName = NULL;
        if (iplHRTFCreate(ctx, &as, &hs, &h) != IPL_STATUS_SUCCESS) return NULL;
        fellBack = 1;
    }
    Head* hd = (Head*)calloc(1, sizeof(Head));
    if (!hd) { iplHRTFRelease(&h); return NULL; }
    hd->rate = rate;
    if (!fellBack) strncpy(hd->path, hrtfPath, sizeof(hd->path) - 1);
    hd->hrtf = h; hd->gain = head_gain(h, rate);
    hd->next = heads; heads = hd;
    return hd;
}
static IPLHRTF hrtf_for(int rate) { Head* h = head_for(rate); return h ? h->hrtf : NULL; }

void spatial_set_hrtf(const char* path) {
    pthread_mutex_lock(&lock);
    strncpy(hrtfPath, path ? path : "", sizeof(hrtfPath) - 1);
    hrtfPath[sizeof(hrtfPath) - 1] = 0;
    pthread_mutex_unlock(&lock);
}

/** The simulation world of one space at one sample rate. Call with [lock] held. */
static World* world(int rate, int kind) {
    for (World* w = worlds; w; w = w->next) if (w->rate == rate && w->kind == kind) return w;
    if (!ensure_context()) return NULL;
    IPLHRTF hrtf = hrtf_for(rate);
    if (!hrtf) return NULL;
    World* w = (World*) calloc(1, sizeof(World));
    if (!w) return NULL;
    w->rate = rate; w->kind = kind; w->hrtf = hrtf;
    const Space* sp = space_of(kind);
    w->scene = make_room(sp, &w->mesh);
    if (w->scene) {
        IPLSimulationSettings ss;
        memset(&ss, 0, sizeof(ss));
        ss.flags = IPL_SIMULATIONFLAGS_REFLECTIONS;
        ss.sceneType = IPL_SCENETYPE_DEFAULT;
        ss.reflectionType = IPL_REFLECTIONEFFECTTYPE_CONVOLUTION;
        ss.maxNumRays = 8192; ss.numDiffuseSamples = 32; ss.maxDuration = sp->ir; ss.maxOrder = ORDER;
        ss.maxNumSources = 4; ss.numThreads = 2; ss.samplingRate = rate; ss.frameSize = FRAME;
        ss.maxNumOcclusionSamples = 1; ss.numVisSamples = 1;
        if (iplSimulatorCreate(ctx, &ss, &w->sim) == IPL_STATUS_SUCCESS) {
            iplSimulatorSetScene(w->sim, w->scene);
            iplSimulatorCommit(w->sim);
        } else w->sim = NULL;
    }
    w->next = worlds; worlds = w;
    return w;
}

/** Ray-traces the room's impulse response for a source at [degrees] / [meters] into a new place with its own effect.
 * Call with [lock] held. */
static Place* simulate(World* w, float degrees, float meters, float irSeconds) {
    if (!w->sim) return NULL;
    Place* p = (Place*) calloc(1, sizeof(Place));
    if (!p) return NULL;
    pthread_mutex_init(&p->mu, NULL);
    IPLSourceSettings srcs = {IPL_SIMULATIONFLAGS_REFLECTIONS};
    if (iplSourceCreate(w->sim, &srcs, &p->source) != IPL_STATUS_SUCCESS) { pthread_mutex_destroy(&p->mu); free(p); return NULL; }
    IPLVector3 d = direction(degrees);
    // In a small space (a car, a bathroom) the speaker stands inside it, 0.25 m from the walls at most.
    const Space* sp = space_of(w->kind);
    float fit = meters;
    if (d.x > 1e-3f) fit = fminf(fit, (sp->x1 - 0.25f) / d.x);
    if (d.x < -1e-3f) fit = fminf(fit, (sp->x0 + 0.25f) / d.x);
    if (d.z > 1e-3f) fit = fminf(fit, (sp->z1 - 0.25f) / d.z);
    if (d.z < -1e-3f) fit = fminf(fit, (sp->z0 + 0.25f) / d.z);
    meters = fmaxf(0.3f, fit);
    IPLSimulationInputs in;
    memset(&in, 0, sizeof(in));
    in.flags = IPL_SIMULATIONFLAGS_REFLECTIONS;
    in.source.right = v3(1, 0, 0); in.source.up = v3(0, 1, 0); in.source.ahead = v3(0, 0, -1);
    in.source.origin = v3(d.x * meters, fminf(EAR + 0.15f, sp->h - 0.2f), d.z * meters);   // a standing speaker's mouth, a bit above the ears
    in.reverbScale[0] = in.reverbScale[1] = in.reverbScale[2] = 1.f;
    in.hybridReverbTransitionTime = 1.f; in.hybridReverbOverlapPercent = 0.25f;
    iplSourceAdd(p->source, w->sim);
    iplSourceSetInputs(p->source, IPL_SIMULATIONFLAGS_REFLECTIONS, &in);
    IPLSimulationSharedInputs sh;
    memset(&sh, 0, sizeof(sh));
    sh.listener = listener_space();
    sh.numRays = 8192; sh.numBounces = 16; sh.duration = irSeconds; sh.order = ORDER; sh.irradianceMinDistance = 1.f;
    iplSimulatorSetSharedInputs(w->sim, IPL_SIMULATIONFLAGS_REFLECTIONS, &sh);
    iplSimulatorCommit(w->sim);
    iplSimulatorRunReflections(w->sim);
    IPLSimulationOutputs out;
    memset(&out, 0, sizeof(out));
    iplSourceGetOutputs(p->source, IPL_SIMULATIONFLAGS_REFLECTIONS, &out);
    p->refl = out.reflections;
    p->refl.type = IPL_REFLECTIONEFFECTTYPE_CONVOLUTION;
    p->refl.numChannels = AMBI;
    p->refl.irSize = (int) (irSeconds * w->rate);
    // The source leaves the simulator (later places do not re-trace it) but stays alive: it owns the IR.
    iplSourceRemove(p->source, w->sim);
    iplSimulatorCommit(w->sim);
    IPLAudioSettings as = {w->rate, FRAME};
    IPLReflectionEffectSettings rs = {IPL_REFLECTIONEFFECTTYPE_CONVOLUTION, (int) (irSeconds * w->rate), AMBI};
    if (iplReflectionEffectCreate(ctx, &as, &rs, &p->effect) != IPL_STATUS_SUCCESS) {
        iplSourceRelease(&p->source); pthread_mutex_destroy(&p->mu); free(p); return NULL;
    }
    return p;
}

static void place_free(Place* p) {
    if (!p) return;
    if (p->effect) iplReflectionEffectRelease(&p->effect);
    if (p->source) iplSourceRelease(&p->source);
    pthread_mutex_destroy(&p->mu);
    free(p);
}

/** A place of the stage for ONE renderer. Call with [lock] held. The room's response hardly changes within 30 degrees
 * or 0.5 m: places are quantised so a handful of simulations (and their memory) cover every seat. The ray tracing is
 * paid once per process: a released renderer returns its places with their convolution histories cleared, and the
 * next renderer (the next event clip, the voice after a stop) takes them over; only two renderers needing the same
 * place at the same moment trace it twice. A place never feeds two renderers, so no history leaks between them. */
static Place* place(World* w, Place** owned, float degrees, float meters) {
    degrees = 30.f * roundf(degrees / 30.f);
    meters = fmaxf(0.5f, 0.5f * roundf(meters / 0.5f));
    int key = (int) lroundf(degrees * 10.f) * 1000 + (int) lroundf(meters * 100.f);
    // Only immutable geometry is shared. Convolution histories belong to ONE Voice.
    for (Place* p = *owned; p; p = p->next) if (p->key == key && p->kind == w->kind) return p;
    for (Place** at = &w->spare; *at; at = &(*at)->next) if ((*at)->key == key) {
        Place* p = *at; *at = p->next;
        p->next = *owned; *owned = p;
        return p;
    }
    // Early field; the independently adjustable diffuse late field is rendered by VoiceRoomRender.
    Place* p = simulate(w, degrees, meters, 0.09f);
    if (!p) return NULL;
    p->key = key;
    p->kind = w->kind;
    p->world = w;
    p->next = *owned; *owned = p;
    return p;
}

/** Room sound of [input] at place [p] (NULL input: the decaying tail). Returns 1 while it still sounds. */
static int place_apply(Place* p, IPLAudioBuffer* input, IPLAudioBuffer* ambi) {
    pthread_mutex_lock(&p->mu);
    int ringing = 1;
    if (input) iplReflectionEffectApply(p->effect, &p->refl, input, ambi, NULL);
    else ringing = iplReflectionEffectGetTail(p->effect, ambi, NULL) == IPL_AUDIOEFFECTSTATE_TAILREMAINING;
    pthread_mutex_unlock(&p->mu);
    return ringing;
}

// ---- frame FIFO: n samples in, n samples out, FRAME samples of latency ----
typedef struct Fifo {
    float* in; int inCh, inN;          // pending input (interleaved), < FRAME frames
    float* out; int outN, outCap;      // ready stereo output (interleaved)
} Fifo;
static int fifo_init(Fifo* f, int inCh) {
    f->inCh = inCh; f->in = (float*) calloc(FRAME * inCh, sizeof(float)); f->inN = 0;
    f->outCap = 4 * FRAME; f->out = (float*) calloc(f->outCap * 2, sizeof(float)); f->outN = FRAME;  // latency
    if (!f->in || !f->out) { free(f->in); free(f->out); f->in = NULL; f->out = NULL; f->outCap = 0; f->outN = 0; return 0; }
    return 1;
}
static void fifo_push_out(Fifo* f, const float* l, const float* r) {
    if (f->outN + FRAME > f->outCap) {
        int nextCap = (f->outN + FRAME) * 2;
        float* grown = (float*) realloc(f->out, nextCap * 2 * sizeof(float));
        if (!grown) return;
        f->out = grown;
        f->outCap = nextCap;
    }
    float* o = f->out + f->outN * 2;
    for (int i = 0; i < FRAME; i++) { o[2 * i] = l[i]; o[2 * i + 1] = r[i]; }
    f->outN += FRAME;
}
static void fifo_pop(Fifo* f, float* dst, int n) {
    int take = n < f->outN ? n : f->outN;
    memcpy(dst, f->out, take * 2 * sizeof(float));
    if (take < n) memset(dst + take * 2, 0, (n - take) * 2 * sizeof(float));
    memmove(f->out, f->out + take * 2, (f->outN - take) * 2 * sizeof(float));
    f->outN -= take;
}
static void fifo_free(Fifo* f) { free(f->in); free(f->out); }
static void fifo_restart(Fifo* f) {
    f->inN = 0; f->outN = FRAME;
    memset(f->in, 0, FRAME * f->inCh * sizeof(float));
    memset(f->out, 0, FRAME * 2 * sizeof(float));
}

static int buffer(IPLAudioBuffer* b, int ch) { return iplAudioBufferAllocate(ctx, ch, FRAME, b) == IPL_STATUS_SUCCESS; }

// ---------------------------------------------------------------- voices and actions
struct Voice {
    int rate;
    IPLHRTF hrtf;
    float headGain;     // the head's level match to the dry author
    Fifo fifo;
    IPLBinauralEffect bin;
    IPLAmbisonicsDecodeEffect dec;
    IPLAudioBuffer mono, binOut, ambi, ambiTail, decOut;
    float angle;        // target place; 0 = the author, dry in the head
    float curAngle, curElev, curGain;   // where the voice is now: it walks to the target (a character moving)
    float elev, gain;   // target elevation and direct level (distance)
    float muffle, curMuffle, lpL, lpR, lpAlpha;   // behind a wall / a door: highs lost (far away voices)
    float shL, shR, shAlpha;   // front/back cue: brighter in front, duller behind (what the pinna does)
    int placed;         // curAngle/curElev valid (a character spoke before)
    int speaker;        // who talks now; every speaker's last position is remembered, so a moved one walks from it
    struct { int id; float angle, elev, gain; } seen[16];
    int seenNext;
    float reflGain, tailGain;
    Place* place;       // where the voice sounds now (NULL: the author, or no room)
    Place* fading;      // the previous place, its room still ringing
    Place* owned;
    int binTail;
};

Voice* voice_create(int rate) {
    if (rate < 8000 || rate > 192000) return NULL;
    pthread_mutex_lock(&lock);
    Head* head = ensure_context() ? head_for(rate) : NULL;
    pthread_mutex_unlock(&lock);
    if (!head) return NULL;
    IPLHRTF hrtf = head->hrtf;
    Voice* v = (Voice*) calloc(1, sizeof(Voice));
    if (!v) return NULL;
    v->rate = rate; v->hrtf = hrtf; v->headGain = head->gain;
    IPLAudioSettings as = {rate, FRAME};
    IPLBinauralEffectSettings bs = {hrtf};
    IPLSpeakerLayout stereo;
    memset(&stereo, 0, sizeof(stereo));
    stereo.type = IPL_SPEAKERLAYOUTTYPE_STEREO;
    IPLAmbisonicsDecodeEffectSettings ds = {stereo, hrtf, ORDER};
    if (iplBinauralEffectCreate(ctx, &as, &bs, &v->bin) != IPL_STATUS_SUCCESS ||
        iplAmbisonicsDecodeEffectCreate(ctx, &as, &ds, &v->dec) != IPL_STATUS_SUCCESS ||
        !buffer(&v->mono, 1) || !buffer(&v->binOut, 2) || !buffer(&v->ambi, AMBI) || !buffer(&v->ambiTail, AMBI) ||
        !buffer(&v->decOut, 2) || !fifo_init(&v->fifo, 1)) {
        voice_release(v);
        return NULL;
    }
    return v;
}

static void decode(IPLAmbisonicsDecodeEffect dec, IPLHRTF hrtf, IPLAudioBuffer* ambi, IPLAudioBuffer* out) {
    IPLAmbisonicsDecodeEffectParams p;
    memset(&p, 0, sizeof(p));
    p.order = ORDER; p.hrtf = hrtf; p.orientation = listener_space(); p.orientation.origin = v3(0, 0, 0); p.binaural = IPL_TRUE;
    iplAmbisonicsDecodeEffectApply(dec, &p, ambi, out);
}

static void voice_frame(Voice* v) {
    float* x = v->mono.data[0];
    float l[FRAME], r[FRAME];
    if (v->angle != 0.f) {
        // Walking pace: about 90 degrees, 30 degrees of height and the distance change per second, smoothly.
        float step = 90.f * FRAME / v->rate, stepE = 30.f * FRAME / v->rate, stepG = 0.6f * FRAME / v->rate;
        if (!v->placed) { v->curAngle = v->angle; v->curElev = v->elev; v->curGain = v->gain; v->placed = 1; }
        float da = v->angle - v->curAngle, de = v->elev - v->curElev, dg = v->gain - v->curGain;
        v->curAngle += fmaxf(-step, fminf(step, da));
        v->curElev += fmaxf(-stepE, fminf(stepE, de));
        v->curGain += fmaxf(-stepG, fminf(stepG, dg));
        for (int k = 0; k < 16; k++) if (v->seen[k].id == v->speaker) {
            v->seen[k].angle = v->curAngle; v->seen[k].elev = v->curElev; v->seen[k].gain = v->curGain; break;
        }
        IPLBinauralEffectParams bp;
        memset(&bp, 0, sizeof(bp));
        bp.direction = direction3(v->curAngle, v->curElev); bp.interpolation = IPL_HRTFINTERPOLATION_BILINEAR;
        // 0.95: crisp, unmistakable HRTF localization (left/right/sides/behind) without 20% mono washout.
        bp.spatialBlend = 0.95f; bp.hrtf = v->hrtf;
        iplBinauralEffectApply(v->bin, &bp, &v->mono, &v->binOut);
        v->binTail = 1;
        float g = v->headGain * v->curGain;
        v->curMuffle += fmaxf(-stepG, fminf(stepG, v->muffle - v->curMuffle));
        float rad = v->curAngle * (float) M_PI / 180.f;
        float c = cosf(rad), s = sinf(rad);
        // Stronger front/back pinna cue (+3.5 dB crisp presence ahead, -6 dB muted behind above ~2.5 kHz)
        // plus subtle lateral ILD emphasis (±2.5 dB) so left, right, sides and back are immediately clear.
        float shelfK = c > 0.f ? 0.50f * c : 0.50f * c;
        float ildL = 1.f - 0.25f * s;
        float ildR = 1.f + 0.25f * s;
        for (int i = 0; i < FRAME; i++) {
            float a = g * ildL * v->binOut.data[0][i], b = g * ildR * v->binOut.data[1][i];
            if (v->curMuffle > 0.001f) {
                v->lpL += v->lpAlpha * (a - v->lpL); v->lpR += v->lpAlpha * (b - v->lpR);
                a += v->curMuffle * (v->lpL - a); b += v->curMuffle * (v->lpR - b);
            }
            v->shL += v->shAlpha * (a - v->shL); v->shR += v->shAlpha * (b - v->shR);
            a += shelfK * (a - v->shL); b += shelfK * (b - v->shR);
            l[i] = a; r[i] = b;
        }
    } else {
        v->lpL = 0.f; v->lpR = 0.f; v->shL = 0.f; v->shR = 0.f;
        for (int i = 0; i < FRAME; i++) { l[i] = x[i]; r[i] = x[i]; }
        // The character's HRTF tail continues instead of being cut.
        if (v->binTail) {
            v->binTail = iplBinauralEffectGetTail(v->bin, &v->binOut) == IPL_AUDIOEFFECTSTATE_TAILREMAINING;
            for (int i = 0; i < FRAME; i++) { l[i] += v->headGain * v->binOut.data[0][i]; r[i] += v->headGain * v->binOut.data[1][i]; }
        }
    }
    // Room: the current place's reflections plus the previous place's ringing tail, decoded once.
    int room = 0;
    if (v->place) {
        place_apply(v->place, &v->mono, &v->ambi);
        for (int c = 0; c < AMBI; c++) for (int i = 0; i < FRAME; i++) v->ambi.data[c][i] *= v->reflGain;
        room = 1;
    }
    if (v->fading) {
        IPLAudioBuffer* into = room ? &v->ambiTail : &v->ambi;
        if (!place_apply(v->fading, NULL, into)) v->fading = NULL;
        for (int c = 0; c < AMBI; c++) for (int i = 0; i < FRAME; i++) {
            float t = into->data[c][i] * v->tailGain;
            if (room) v->ambi.data[c][i] += t; else v->ambi.data[c][i] = t;
        }
        room = 1;
    }
    if (room) {
        decode(v->dec, v->hrtf, &v->ambi, &v->decOut);
        for (int i = 0; i < FRAME; i++) { l[i] += v->decOut.data[0][i]; r[i] += v->decOut.data[1][i]; }
    }
    fifo_push_out(&v->fifo, l, r);
}

void voice_process(Voice* v, const float* in, int n, int speaker, float angle, float elevation, float meters, float roomGain, int kind, float* out) {
    Place* p = NULL;
    // kind < 0: open air (the street, a field): no walls, the voice stays clean.
    if (angle != 0.f && roomGain > 0.f && kind >= 0) {
        pthread_mutex_lock(&lock);
        World* w = world(v->rate, kind);
        p = w ? place(w, &v->owned, angle, meters) : NULL;
        pthread_mutex_unlock(&lock);
    }
    if (p != v->place) {
        // The previous place keeps ringing out under the next voice instead of being cut.
        if (v->place) { v->fading = v->place; v->tailGain = v->reflGain; }
        v->place = p;
        if (v->fading == p) v->fading = NULL;
    }
    // Another speaker appears at their own place at once; the same speaker (also after the author's remark «…и встала»)
    // walks from where they were to where they are now.
    if (angle != 0.f && speaker != v->speaker) {
        v->speaker = speaker; v->placed = 0;
        int found = -1;
        for (int k = 0; k < 16; k++) if (v->seen[k].id == speaker) { found = k; break; }
        if (found >= 0) {
            v->curAngle = v->seen[found].angle; v->curElev = v->seen[found].elev; v->curGain = v->seen[found].gain; v->placed = 1;
        } else {
            found = v->seenNext; v->seenNext = (v->seenNext + 1) % 16;
            v->seen[found].id = speaker; v->seen[found].angle = angle; v->seen[found].elev = elevation;
            v->seen[found].gain = 1.f;
        }
    }
    v->angle = angle;
    v->elev = elevation;
    // Nearer is louder, farther quieter (gently: the voice must stay clear), relative to the stage distance.
    // The normal stage and the foreground author keep the dry reference level. Distance is an intentional cue.
    v->gain = speaker == 1 && fabsf(angle) < 1.f && meters < 1.f ? 1.f :   // the author in front (0.9 m)
        fmaxf(0.6f, fminf(1.4f, powf(1.2f / fmaxf(0.3f, meters), 0.6f)));
    // Beyond the room (about 3 m: «вышел», behind the door, «из кухни») the voice is muffled like through a wall;
    // «отошёл» (about 2 m) stays clear, only farther.
    v->muffle = fmaxf(0.f, fminf(0.8f, (meters - 2.6f) / 1.5f));
    if (v->lpAlpha == 0.f) v->lpAlpha = 1.f - expf(-2.f * (float) M_PI * 1200.f / v->rate);
    if (v->shAlpha == 0.f) v->shAlpha = 1.f - expf(-2.f * (float) M_PI * 3000.f / v->rate);
    v->reflGain = roomGain;
    int i = 0;
    while (i < n) {
        int take = FRAME - v->fifo.inN;
        if (take > n - i) take = n - i;
        memcpy(v->fifo.in + v->fifo.inN, in + i, take * sizeof(float));
        v->fifo.inN += take; i += take;
        if (v->fifo.inN == FRAME) {
            memcpy(v->mono.data[0], v->fifo.in, FRAME * sizeof(float));
            voice_frame(v);
            v->fifo.inN = 0;
        }
    }
    fifo_pop(&v->fifo, out, n);
}

void voice_release(Voice* v) {
    if (!v) return;
    pthread_mutex_lock(&lock);
    while (v->owned) {
        Place* p = v->owned; v->owned = p->next;
        if (p->world && v->mono.data && v->ambi.data) {
            // Clear the history by running silence through it (iplReflectionEffectReset would also drop the IR the
            // effect took over, and the place would lose its room for good).
            for (int c = 0; c < v->mono.numChannels; c++) memset(v->mono.data[c], 0, FRAME * sizeof(float));
            for (int k = 0; k <= p->refl.irSize / FRAME + 1; k++) iplReflectionEffectApply(p->effect, &p->refl, &v->mono, &v->ambi, NULL);
            p->next = p->world->spare; p->world->spare = p;
        }
        else place_free(p);
    }
    pthread_mutex_unlock(&lock);
    if (v->bin) iplBinauralEffectRelease(&v->bin);
    if (v->dec) iplAmbisonicsDecodeEffectRelease(&v->dec);
    if (v->ambiTail.data) iplAudioBufferFree(ctx, &v->ambiTail);
    if (v->mono.data) iplAudioBufferFree(ctx, &v->mono);
    if (v->binOut.data) iplAudioBufferFree(ctx, &v->binOut);
    if (v->ambi.data) iplAudioBufferFree(ctx, &v->ambi);
    if (v->decOut.data) iplAudioBufferFree(ctx, &v->decOut);
    if (v->fifo.in) fifo_free(&v->fifo);
    free(v);
}
void voice_restart(Voice* v) {
    if (!v) return;
    fifo_restart(&v->fifo);
    if (v->bin) iplBinauralEffectReset(v->bin);
    if (v->dec) iplAmbisonicsDecodeEffectReset(v->dec);
    v->binTail = 0; v->fading = NULL;
    v->lpL = 0.f; v->lpR = 0.f; v->shL = 0.f; v->shR = 0.f;
}

// ---------------------------------------------------------------- background bed: virtual 5.1 in the room
struct Bed {
    World* w;
    IPLHRTF hrtf;
    Fifo fifo;
    IPLVirtualSurroundEffect vs;
    IPLAmbisonicsDecodeEffect dec;
    IPLAudioBuffer surround, vsOut, monoL, monoR, ambiL, ambiR, decOut;
    Place *placeL, *placeR;
    float dry, virt, side, reflGain, bassAlpha, bassL, bassR;
    float air, airAlpha, airL, airR;   // distance: high frequencies lost in the air (location beds)
    float frAlpha, frL, frR, frC, rsAlpha, rsL, rsR;   // front brighter, surrounds duller (front/back cue)
    float* apL; float* apR; int apLN, apRN, apLAt, apRAt;
    float bassBuf[2][FRAME];
    // Delay-align dry & bass to the measured HRTF group delay of virtual surround (eliminates comb filtering).
    int vsDelay, dAt;
    float *dDryL, *dDryR, *dBassL, *dBassR;
};

static int measure_vs_delay(IPLVirtualSurroundEffect vs, IPLHRTF hrtf, IPLAudioBuffer* surround, IPLAudioBuffer* out) {
    for (int c = 0; c < 6; c++) memset(surround->data[c], 0, FRAME * sizeof(float));
    surround->data[0][0] = 1.f;
    IPLVirtualSurroundEffectParams vp = {hrtf};
    float best = 0.f; int bestIdx = 0;
    for (int f = 0; f < 2; f++) {
        if (f == 1) surround->data[0][0] = 0.f;
        iplVirtualSurroundEffectApply(vs, &vp, surround, out);
        for (int i = 0; i < FRAME; i++) {
            float e = fabsf(out->data[0][i]);
            if (e > best) { best = e; bestIdx = f * FRAME + i; }
        }
    }
    iplVirtualSurroundEffectReset(vs);
    for (int c = 0; c < 6; c++) memset(surround->data[c], 0, FRAME * sizeof(float));
    return bestIdx > FRAME ? FRAME : bestIdx;
}

Bed* bed_create(int rate, int music, int depth) {
    if (rate < 8000 || rate > 192000) return NULL;
    pthread_mutex_lock(&lock);
    World* w = world(rate, 0);
    float amount = (depth < 0 ? 0 : depth > 100 ? 100 : depth) / 100.f;
    // Music already carries its own studio acoustics; skipping per-track room ray-tracing avoids double reverb
    // and eliminates the 8192-ray global-lock stall on every track start / 30 s crossfade.
    Place* pl = NULL;
    Place* pr = NULL;
    IPLHRTF hrtf = w ? hrtf_for(rate) : NULL;
    pthread_mutex_unlock(&lock);
    if (!w || !hrtf) return NULL;
    Bed* b = (Bed*) calloc(1, sizeof(Bed));
    if (!b) return NULL;
    b->hrtf = hrtf;
    b->w = w; b->placeL = pl; b->placeR = pr;
    IPLAudioSettings as = {rate, FRAME};
    IPLSpeakerLayout s51;
    memset(&s51, 0, sizeof(s51));
    s51.type = IPL_SPEAKERLAYOUTTYPE_SURROUND_5_1;
    IPLVirtualSurroundEffectSettings vss = {s51, hrtf};
    IPLSpeakerLayout stereo;
    memset(&stereo, 0, sizeof(stereo));
    stereo.type = IPL_SPEAKERLAYOUTTYPE_STEREO;
    IPLAmbisonicsDecodeEffectSettings ds = {stereo, hrtf, ORDER};
    if (iplVirtualSurroundEffectCreate(ctx, &as, &vss, &b->vs) != IPL_STATUS_SUCCESS ||
        iplAmbisonicsDecodeEffectCreate(ctx, &as, &ds, &b->dec) != IPL_STATUS_SUCCESS ||
        !buffer(&b->surround, 6) || !buffer(&b->vsOut, 2) || !buffer(&b->monoL, 1) || !buffer(&b->monoR, 1) ||
        !buffer(&b->ambiL, AMBI) || !buffer(&b->ambiR, AMBI) || !buffer(&b->decOut, 2)) {
        bed_release(b);
        return NULL;
    }
    b->vsDelay = measure_vs_delay(b->vs, b->hrtf, &b->surround, &b->vsOut);
    if (b->vsDelay > 0) {
        b->dDryL = (float*) calloc(b->vsDelay, sizeof(float));
        b->dDryR = (float*) calloc(b->vsDelay, sizeof(float));
        b->dBassL = (float*) calloc(b->vsDelay, sizeof(float));
        b->dBassR = (float*) calloc(b->vsDelay, sizeof(float));
        if (!b->dDryL || !b->dDryR || !b->dBassL || !b->dBassR) {
            bed_release(b);
            return NULL;
        }
    }
    // The dry stereo fades as the bed moves into the room; music keeps more of its frontal image.
    b->dry = 1.f - amount;
    b->virt = amount;
    b->side = (music ? 0.35f : 0.65f) * amount;   // decorrelated side energy only -> clean surrounds without comb
    b->reflGain = 0.f;
    b->bassAlpha = 1.f - expf(-2.f * (float) M_PI * 160.f / rate);
    // A sea or a street «over there»: the far bed loses its top like real distance (up to about -6 dB above
    // ~3.5 kHz at full depth), while the level match keeps it clearly audible. Music keeps its full range.
    b->air = music ? 0.f : 0.5f * amount;
    b->airAlpha = 1.f - expf(-2.f * (float) M_PI * 3500.f / rate);
    b->frAlpha = 1.f - expf(-2.f * (float) M_PI * 3000.f / rate);
    b->rsAlpha = 1.f - expf(-2.f * (float) M_PI * 4500.f / rate);
    b->apLN = (int) (rate * 0.0137f); if (b->apLN < 1) b->apLN = 1;
    b->apRN = (int) (rate * 0.0191f); if (b->apRN < 1) b->apRN = 1;
    b->apL = (float*) calloc(b->apLN, sizeof(float)); b->apR = (float*) calloc(b->apRN, sizeof(float));
    if (!b->apL || !b->apR || !fifo_init(&b->fifo, 2)) {
        bed_release(b);
        return NULL;
    }
    return b;
}

static float allpass(float* d, int n, int* at, float x) {
    float delayed = d[*at], y = delayed - 0.55f * x;
    d[*at] = x + 0.55f * y;
    if (++*at == n) *at = 0;
    return y;
}

static void bed_frame(Bed* b) {
    // Steam Audio 5.1 order: front L, front R, centre, LFE, surround L, surround R.
    float** s = b->surround.data;
    for (int i = 0; i < FRAME; i++) {
        float l = b->fifo.in[2 * i], r = b->fifo.in[2 * i + 1];
        // Bass bypasses the HRTFs (delay-aligned below): no cancellation, full body.
        b->bassL += b->bassAlpha * (l - b->bassL); b->bassR += b->bassAlpha * (r - b->bassR);
        b->bassBuf[0][i] = b->bassL; b->bassBuf[1][i] = b->bassR;
        float ml = l - b->bassL, mr = r - b->bassR;
        if (b->air > 0.f) {
            b->airL += b->airAlpha * (ml - b->airL); b->airR += b->airAlpha * (mr - b->airR);
            ml = ml * (1.f - b->air) + b->airL * b->air; mr = mr * (1.f - b->air) + b->airR * b->air;
        }
        float side = (ml - mr) * 0.5f;
        // Front L/R naturally form a phase-coherent phantom center; do NOT duplicate into s[2] (Center) or
        // feed front mono into surrounds (which caused 5-way comb filtering on center instruments).
        b->frL += b->frAlpha * (ml - b->frL); b->frR += b->frAlpha * (mr - b->frR);
        s[0][i] = ml + 0.25f * (ml - b->frL);
        s[1][i] = mr + 0.25f * (mr - b->frR);
        s[2][i] = 0.f;
        s[3][i] = 0.f;
        float sl = allpass(b->apL, b->apLN, &b->apLAt, side);
        float sr = allpass(b->apR, b->apRN, &b->apRAt, -side);
        b->rsL += b->rsAlpha * (sl - b->rsL); b->rsR += b->rsAlpha * (sr - b->rsR);
        s[4][i] = b->side * (0.4f * sl + 0.6f * b->rsL);
        s[5][i] = b->side * (0.4f * sr + 0.6f * b->rsR);
        b->monoL.data[0][i] = ml; b->monoR.data[0][i] = mr;
    }
    IPLVirtualSurroundEffectParams vp = {b->hrtf};
    iplVirtualSurroundEffectApply(b->vs, &vp, &b->surround, &b->vsOut);
    float l[FRAME], r[FRAME];
    for (int i = 0; i < FRAME; i++) {
        float dryL = b->monoL.data[0][i], dryR = b->monoR.data[0][i];
        float basL = b->bassBuf[0][i], basR = b->bassBuf[1][i];
        if (b->vsDelay > 0) {
            int at = b->dAt;
            float odL = b->dDryL[at], odR = b->dDryR[at];
            float obL = b->dBassL[at], obR = b->dBassR[at];
            b->dDryL[at] = dryL; b->dDryR[at] = dryR;
            b->dBassL[at] = basL; b->dBassR[at] = basR;
            if (++b->dAt == b->vsDelay) b->dAt = 0;
            dryL = odL; dryR = odR; basL = obL; basR = obR;
        }
        l[i] = basL + b->dry * dryL + b->virt * b->vsOut.data[0][i];
        r[i] = basR + b->dry * dryR + b->virt * b->vsOut.data[1][i];
    }
    fifo_push_out(&b->fifo, l, r);
}

void bed_process(Bed* b, const float* in, int n, float* out) {
    int i = 0;
    while (i < n) {
        int take = FRAME - b->fifo.inN;
        if (take > n - i) take = n - i;
        memcpy(b->fifo.in + b->fifo.inN * 2, in + i * 2, take * 2 * sizeof(float));
        b->fifo.inN += take; i += take;
        if (b->fifo.inN == FRAME) { bed_frame(b); b->fifo.inN = 0; }
    }
    fifo_pop(&b->fifo, out, n);
}

void bed_release(Bed* b) {
    if (!b) return;
    if (b->vs) iplVirtualSurroundEffectRelease(&b->vs);
    if (b->placeL) {
        pthread_mutex_lock(&lock);   // sources belong to the shared simulator
        place_free(b->placeL);
        pthread_mutex_unlock(&lock);
    }
    if (b->dec) iplAmbisonicsDecodeEffectRelease(&b->dec);
    IPLAudioBuffer* bufs[] = {&b->surround, &b->vsOut, &b->monoL, &b->monoR, &b->ambiL, &b->ambiR, &b->decOut};
    for (int i = 0; i < 7; i++) if (bufs[i]->data) iplAudioBufferFree(ctx, bufs[i]);
    free(b->apL); free(b->apR);
    free(b->dDryL); free(b->dDryR); free(b->dBassL); free(b->dBassR);
    if (b->fifo.in) fifo_free(&b->fifo);
    free(b);
}
void bed_restart(Bed* b) {
    if (!b) return;
    fifo_restart(&b->fifo);
    if (b->vs) iplVirtualSurroundEffectReset(b->vs);
    b->bassL = b->bassR = b->airL = b->airR = b->frL = b->frR = b->frC = b->rsL = b->rsR = 0.f;
    if (b->apL) memset(b->apL, 0, b->apLN * sizeof(float));
    if (b->apR) memset(b->apR, 0, b->apRN * sizeof(float));
    b->apLAt = b->apRAt = 0;
    if (b->vsDelay > 0) {
        memset(b->dDryL, 0, b->vsDelay * sizeof(float));
        memset(b->dDryR, 0, b->vsDelay * sizeof(float));
        memset(b->dBassL, 0, b->vsDelay * sizeof(float));
        memset(b->dBassR, 0, b->vsDelay * sizeof(float));
        b->dAt = 0;
    }
}

int spatial_frame(void) { return FRAME; }

#pragma once
#include "phonon.h"
#ifdef __cplusplus
extern "C" {
#endif
typedef struct Voice Voice;
typedef struct Bed Bed;
Voice* voice_create(int rate);
/** n mono samples in, n interleaved stereo frames out. angle 0 = the author (dry, centre). */
/** kind: the space of the scene (index of SPACES), negative = open air without reflections. */
/** speaker: who talks (any stable id); the same speaker at a new place walks there, another one appears at once. */
void voice_process(Voice* v, const float* in, int n, int speaker, float angle, float elevation, float meters, float roomGain, int kind, float* out);
void voice_release(Voice* v);
/** Start a new PCM request after its delayed samples have been drained; room history is preserved. */
void voice_restart(Voice* v);
Bed* bed_create(int rate, int music, int depth);
/** n interleaved stereo frames in and out. */
void bed_process(Bed* b, const float* in, int n, float* out);
void bed_release(Bed* b);
void bed_restart(Bed* b);
int spatial_frame(void);
/** The head (SOFA file) for renderers created from now on; NULL or "" — Steam Audio's own. */
void spatial_set_hrtf(const char* path);
#ifdef __cplusplus
}
#endif

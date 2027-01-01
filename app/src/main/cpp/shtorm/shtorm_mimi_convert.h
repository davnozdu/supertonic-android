/* Makes the weight file of shtorm_mimi.h from the mimi_decoder.onnx already on the device, so nothing has to be
 * downloaded for it. The result is byte for byte that of private/tools/shtorm_c/export_shtorm_mimi.py.
 * Only this graph is understood: tensors are found by name and every size is checked. */
#ifndef SKAZ_SHTORM_MIMI_CONVERT_H
#define SKAZ_SHTORM_MIMI_CONVERT_H

#include <algorithm>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <fstream>
#include <iterator>
#include <map>
#include <string>
#include <utility>
#include <vector>
#include <unistd.h>
#include "shtorm_main.h"

namespace smimi_convert {

struct Span {
    const uint8_t* p = nullptr; const uint8_t* e = nullptr;
    /* Next protobuf field: number, value (varint) or body (bytes). false at the end or on broken data. */
    bool next(uint32_t& field, uint64_t& value, Span& body) {
        uint64_t key;
        if (p >= e || !varint(key)) return false;
        field = uint32_t(key >> 3); value = 0; body = Span();
        uint64_t n = 0;
        switch (key & 7) {
            case 0: return varint(value);
            case 1: n = 8; break;
            case 2: if (!varint(n)) return false; break;
            case 5: n = 4; break;
            default: return false;
        }
        if (n > uint64_t(e - p)) return false;
        body.p = p; body.e = p + n; p += n;
        return true;
    }
    bool varint(uint64_t& v) {
        v = 0;
        for (int s = 0; s < 64 && p < e; s += 7) { uint8_t b = *p++; v |= uint64_t(b & 127) << s; if (!(b & 128)) return true; }
        return false;
    }
    std::string str() const { return std::string(reinterpret_cast<const char*>(p), size_t(e - p)); }
};

struct Tensor { std::vector<size_t> dims; std::vector<float> v; };

inline bool tensor(Span s, std::string& name, Tensor& t) {
    uint32_t f; uint64_t v, type = 0; Span b, raw, floats;
    while (s.next(f, v, b)) {
        if (f == 1) { if (b.p) { uint64_t d; while (b.p < b.e && b.varint(d)) t.dims.push_back(size_t(d)); } else t.dims.push_back(size_t(v)); }
        else if (f == 2) type = v;
        else if (f == 4 && b.p) floats = b;
        else if (f == 8) name = b.str();
        else if (f == 9) raw = b;
    }
    if (type != 1) return false;
    if (!raw.p) raw = floats;
    size_t n = 1;
    for (size_t d : t.dims) n *= d;
    if (!raw.p || size_t(raw.e - raw.p) != n * 4) return false;
    t.v.resize(n);
    memcpy(t.v.data(), raw.p, n * 4);
    return true;
}

struct Item { std::string name; uint32_t type; std::vector<uint32_t> shape; std::string bytes; };

class Writer {
public:
    std::vector<Item> items;
    void plain(const std::string& name, const std::vector<size_t>& shape, const std::vector<float>& v) {
        Item i; i.name = name; i.type = 0;
        for (size_t d : shape) i.shape.push_back(uint32_t(d));
        i.bytes.assign(reinterpret_cast<const char*>(v.data()), v.size() * 4);
        items.push_back(std::move(i));
    }
    /* [rows, cols] -> FP16 panels of 16 rows */
    void panels(const std::string& name, size_t rows, size_t cols, const std::vector<float>& v) {
        const size_t nr = 16, count = (rows + nr - 1) / nr;
        std::vector<uint16_t> h(count * nr * cols, 0);
        for (size_t r = 0; r < rows; ++r) for (size_t c = 0; c < cols; ++c) h[(r / nr) * cols * nr + c * nr + r % nr] = smain_f2h(v[r * cols + c]);
        Item i; i.name = name; i.type = 3; i.shape = {uint32_t(rows), uint32_t(cols)};
        i.bytes.assign(reinterpret_cast<const char*>(h.data()), h.size() * 2);
        items.push_back(std::move(i));
    }
    bool save(const std::string& path) const {
        auto align = [](uint64_t n) { return (n + 63) & ~uint64_t(63); };
        uint64_t off = align(16 + 96 * items.size());
        std::string table;
        std::vector<uint64_t> at;
        auto put = [&](const void* p, size_t n) { table.append(static_cast<const char*>(p), n); };
        for (const Item& i : items) {
            char name[56] = {0};
            memcpy(name, i.name.data(), std::min<size_t>(i.name.size(), 55));
            uint32_t rank = uint32_t(i.shape.size()), dims[4] = {0, 0, 0, 0};
            for (size_t k = 0; k < i.shape.size() && k < 4; ++k) dims[k] = i.shape[k];
            uint64_t size = i.bytes.size();
            put(name, 56); put(&i.type, 4); put(&rank, 4); put(dims, 16); put(&off, 8); put(&size, 8);
            at.push_back(off);
            off = align(off + size);
        }
        const std::string part = path + "." + std::to_string(getpid()) + ".part";
        FILE* f = fopen(part.c_str(), "wb");
        if (!f) return false;
        uint32_t head[3] = {1, uint32_t(items.size()), 0};
        uint64_t pos = 16 + table.size();
        bool ok = fwrite("XTTS", 4, 1, f) == 1 && fwrite(head, 12, 1, f) == 1 && fwrite(table.data(), 1, table.size(), f) == table.size();
        const char zero[64] = {0};
        auto pad = [&](uint64_t to) { size_t n = size_t(to - pos); ok = ok && fwrite(zero, 1, n, f) == n; pos = to; };
        for (size_t k = 0; k < items.size() && ok; ++k) {
            pad(at[k]);
            ok = fwrite(items[k].bytes.data(), 1, items[k].bytes.size(), f) == items[k].bytes.size();
            pos += items[k].bytes.size();
        }
        if (ok) pad(off);
        ok = ok && fflush(f) == 0 && fsync(fileno(f)) == 0;
        ok = fclose(f) == 0 && ok;
        if (!ok || rename(part.c_str(), path.c_str()) != 0) { remove(part.c_str()); return false; }
        return true;
    }
};

inline bool convert(const std::string& onnx, const std::string& out) {
    std::string file;
    { std::ifstream in(onnx, std::ios::binary); if (!in) return false; file.assign(std::istreambuf_iterator<char>(in), {}); }
    Span model; model.p = reinterpret_cast<const uint8_t*>(file.data()); model.e = model.p + file.size();
    std::map<std::string, Tensor> w;
    std::vector<Tensor> mats, consts;       /* unnamed MatMul weights and the float constants, in file order */
    uint32_t f; uint64_t v; Span graph, b;
    while (model.next(f, v, graph)) if (f == 7) {
        Span g = graph;
        while (g.next(f, v, b)) {
            std::string name; Tensor t;
            if (f == 5) {
                if (!tensor(b, name, t)) return false;
                if (name.compare(0, 14, "onnx::MatMul_1") == 0) mats.push_back(std::move(t)); else w[name] = std::move(t);
            } else if (f == 1 && consts.size() < 2) {
                Span node = b, attr, val;
                std::string op;
                std::vector<Span> attrs;
                while (node.next(f, v, attr)) { if (f == 4) op = attr.str(); else if (f == 5) attrs.push_back(attr); }
                if (op != "Constant") continue;
                for (Span a : attrs) while (a.next(f, v, val))
                    if (f == 5) { Tensor c; if (tensor(val, name, c) && c.v.size() == 32) consts.push_back(std::move(c)); }
            }
        }
    }
    if (mats.size() != 8 || consts.size() != 2) return false;
    bool ok = true;
    auto get = [&](const std::string& suffix, std::vector<size_t> dims) -> const std::vector<float>& {
        static const std::vector<float> none;
        for (auto& e : w) if (e.first.size() >= suffix.size() && e.first.compare(e.first.size() - suffix.size(), suffix.size(), suffix) == 0) {
            if (e.second.dims == dims) return e.second.v;
            break;
        }
        ok = false;
        return none;
    };
    Writer o;
    o.plain("std", {32}, consts[0].v);
    o.plain("mean", {32}, consts[1].v);
    const auto& proj = get("output_proj.weight", {512, 32, 1});
    if (!ok) return false;
    o.panels("proj_w", 512, 32, proj);
    const auto& up = get("upsample.convtr.convtr.weight", {512, 1, 32});
    if (!ok) return false;
    std::vector<float> t(512 * 32);
    for (size_t c = 0; c < 512; ++c) for (size_t j = 0; j < 32; ++j) t[j * 512 + c] = up[c * 32 + j];
    o.plain("up_w", {32, 512}, t);
    for (size_t l = 0; l < 2; ++l) {
        static const char* names[4] = {"qkv_w", "o_w", "l1_w", "l2_w"};
        static const size_t in[4] = {512, 512, 512, 2048}, to[4] = {1536, 512, 2048, 512};
        const std::string p = "l" + std::to_string(l) + ".", s = "layers." + std::to_string(l) + ".";
        for (size_t k = 0; k < 4; ++k) {
            const Tensor& m = mats[l * 4 + k];
            if (m.dims != std::vector<size_t>{in[k], to[k]}) return false;
            t.assign(in[k] * to[k], 0);
            for (size_t i = 0; i < in[k]; ++i) for (size_t j = 0; j < to[k]; ++j) t[j * in[k] + i] = m.v[i * to[k] + j];
            o.panels(p + names[k], to[k], in[k], t);
        }
        for (const char* k : {"1", "2"}) {
            const std::string n(k);
            o.plain(p + "n" + n + "_w", {512}, get(s + "norm" + n + ".weight", {512}));
            o.plain(p + "n" + n + "_b", {512}, get(s + "norm" + n + ".bias", {512}));
            o.plain(p + "s" + n, {512}, get(s + "layer_scale_" + n + ".scale", {512}));
        }
    }
    if (!ok) return false;
    auto conv = [&](int id, const std::string& name, size_t out_ch, size_t in_ch, size_t k) {
        const auto& a = get(name + ".weight", {out_ch, in_ch, k});
        const auto& bias = get(name + ".bias", {out_ch});
        if (!ok) return;
        std::vector<float> m(a.size());
        for (size_t r = 0; r < out_ch; ++r) for (size_t c = 0; c < in_ch; ++c) for (size_t j = 0; j < k; ++j)
            m[(r * k + j) * in_ch + c] = a[(r * in_ch + c) * k + j];
        o.panels("c" + std::to_string(id) + "_w", out_ch, in_ch * k, m);
        o.plain("c" + std::to_string(id) + "_b", {out_ch}, bias);
    };
    auto raise = [&](int id, const std::string& name, size_t in_ch, size_t out_ch, size_t s) {
        const auto& a = get(name + ".weight", {in_ch, out_ch, 2 * s});
        const auto& bias = get(name + ".bias", {out_ch});
        if (!ok) return;
        std::vector<float> m(a.size()), bb(s * out_ch);
        for (size_t j = 0; j < s; ++j) for (size_t r = 0; r < out_ch; ++r) {
            float* row = m.data() + (j * out_ch + r) * 2 * in_ch;
            for (size_t c = 0; c < in_ch; ++c) {
                const float* k = a.data() + (c * out_ch + r) * 2 * s;
                row[c] = k[s + j];              /* the previous row, then the current one */
                row[in_ch + c] = k[j];
            }
            bb[j * out_ch + r] = bias[r];
        }
        o.panels("c" + std::to_string(id) + "_w", s * out_ch, 2 * in_ch, m);
        o.plain("c" + std::to_string(id) + "_b", {s * out_ch}, bb);
    };
    const std::string d = "decoder.model.";
    conv(0, d + "0.conv", 512, 512, 7);
    raise(1, d + "2.convtr", 512, 256, 6);
    conv(2, d + "3.block.1.conv", 128, 256, 3);
    conv(3, d + "3.block.3.conv", 256, 128, 1);
    raise(4, d + "5.convtr", 256, 128, 5);
    conv(5, d + "6.block.1.conv", 64, 128, 3);
    conv(6, d + "6.block.3.conv", 128, 64, 1);
    raise(7, d + "8.convtr", 128, 64, 4);
    conv(8, d + "9.block.1.conv", 32, 64, 3);
    conv(9, d + "9.block.3.conv", 64, 32, 1);
    conv(10, d + "11.conv", 1, 64, 3);
    return ok && o.save(out);
}

}  // namespace smimi_convert

#endif /* SKAZ_SHTORM_MIMI_CONVERT_H */

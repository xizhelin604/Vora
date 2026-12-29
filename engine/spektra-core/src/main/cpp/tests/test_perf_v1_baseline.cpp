/*
 * Spektrafilm for Android — Phase 1 perf optimization pixel-identity baseline test.
 * GPLv3. Film modeling powered by spektrafilm.
 *
 * Verifies 100% bit-exact (0 ULP) pixel checksums against locked pre-optimization
 * baselines across representative presets (with halation, without halation / strength=0,
 * B&W silver stock, couplers=0, grain=0) on a deterministic 64x48 synthetic ProPhoto RGB
 * test frame containing smooth gradients, colour patches, and bright specular highlights.
 */
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <string>
#include <vector>

#include "spektra.h"

namespace {

constexpr int kW = 64;
constexpr int kH = 48;

// Locked pre-optimization bit-exact FNV-1a64 checksums recorded before Phase 1 engine edits.
constexpr uint64_t kExpectedCinestill800tHalation = 0x5245b79a6dc7a3b0ULL;
constexpr uint64_t kExpectedPortra400Clear        = 0x0de303c75284c06fULL;
constexpr uint64_t kExpectedPortra400NoHal        = 0x5c7cd7d679245c2dULL;
constexpr uint64_t kExpectedTriX400Bw             = 0xa65bf3bd3f70c754ULL;
constexpr uint64_t kExpectedPortra400NoCouplers   = 0xbaf0bdc8a256d10dULL;

std::vector<float> make_synthetic_frame() {
    std::vector<float> rgb(static_cast<size_t>(kW) * kH * 3);
    for (int y = 0; y < kH; ++y) {
        const float v = static_cast<float>(y) / static_cast<float>(kH - 1);
        for (int x = 0; x < kW; ++x) {
            const float u = static_cast<float>(x) / static_cast<float>(kW - 1);
            float r = 0.02f + 0.55f * u + 0.15f * v;
            float g = 0.03f + 0.40f * v + 0.12f * (1.0f - u);
            float b = 0.02f + 0.45f * (1.0f - u) + 0.18f * v;
            if (y >= 4 && y < 16) {
                if (x >= 4 && x < 18) { r = 0.65f; g = 0.12f; b = 0.08f; }
                else if (x >= 22 && x < 36) { r = 0.10f; g = 0.55f; b = 0.16f; }
                else if (x >= 40 && x < 54) { r = 0.09f; g = 0.18f; b = 0.62f; }
            }
            const float dx = static_cast<float>(x - 46);
            const float dy = static_cast<float>(y - 30);
            if (dx * dx + dy * dy <= 25.0f) {
                r = 5.2f;
                g = 4.6f;
                b = 3.9f;
            }
            const size_t idx = (static_cast<size_t>(y) * kW + x) * 3;
            rgb[idx + 0] = r;
            rgb[idx + 1] = g;
            rgb[idx + 2] = b;
        }
    }
    return rgb;
}

uint64_t fnv1a_floats(const float* data, size_t count) {
    uint64_t h = 0xcbf29ce484222325ULL;
    const unsigned char* bytes = reinterpret_cast<const unsigned char*>(data);
    const size_t nbytes = count * sizeof(float);
    for (size_t i = 0; i < nbytes; ++i) {
        h ^= static_cast<uint64_t>(bytes[i]);
        h *= 0x100000001b3ULL;
    }
    return h;
}

bool render_case(spk_engine* eng, const std::vector<float>& src,
                 const spk_params& params, std::vector<float>* out,
                 uint64_t* out_hash, std::string* out_timings = nullptr) {
    spk_image in{const_cast<float*>(src.data()), kW, kH, SPK_CS_PROPHOTO};
    spk_image o{};
    const spk_status st = spk_simulate(eng, &in, &params, &o);
    if (st != SPK_OK) {
        std::fprintf(stderr, "spk_simulate failed (%s): %s\n",
                     spk_status_str(st), spk_last_error_message());
        return false;
    }
    if (out_timings) {
        char buf[1024] = {};
        spk_stage_timings(buf, sizeof(buf));
        *out_timings = buf;
    }
    const size_t count = static_cast<size_t>(o.width) * o.height * 3;
    out->assign(o.data, o.data + count);
    spk_image_free(&o);
    *out_hash = fnv1a_floats(out->data(), out->size());
    return true;
}

bool bit_identical(const std::vector<float>& a, const std::vector<float>& b,
                   double* max_abs_out) {
    if (a.size() != b.size()) return false;
    double worst = 0.0;
    for (size_t i = 0; i < a.size(); ++i) {
        const double d = std::fabs(static_cast<double>(a[i]) - static_cast<double>(b[i]));
        if (d > worst) worst = d;
    }
    *max_abs_out = worst;
    return std::memcmp(a.data(), b.data(), a.size() * sizeof(float)) == 0;
}

spk_params base_params(const char* film, const char* print) {
    spk_params p;
    spk_default_params(&p);
    p.film_profile = film;
    p.print_profile = print;
    p.auto_exposure = 0;
    p.exposure_compensation_ev = 0.15f;
    p.print_exposure_compensation = 0;
    p.scanner_unsharp[0] = 0.0f;
    p.scanner_unsharp[1] = 0.0f;
    p.scanner_lens_blur = 0.0f;
    p.glare_active = 0;
    p.print_glare_active = 0;
    p.dir_diffusion_size_um = 0.0f;
    p.dir_diffusion_tail_um = 0.0f;
    p.halation_scatter_amount = 0.0f;
    p.output_color_space = SPK_CS_SRGB;
    p.output_cctf_encoding = 1;
    p.film_format_mm = 1.2f;
    p.disable_buffer_memos = 1;
    return p;
}

}  // namespace

int main(int argc, char** argv) {
    if (argc < 2) {
        std::fprintf(stderr, "usage: %s <asset_dir>\n", argv[0]);
        return 2;
    }
    spk_engine* eng = nullptr;
    if (spk_engine_create(argv[1], &eng) != SPK_OK) {
        std::fprintf(stderr, "failed to create engine\n");
        return 2;
    }
    const std::vector<float> frame = make_synthetic_frame();
    int failures = 0;

    auto check = [&](bool ok, const char* label) {
        std::printf("[%s] %s\n", ok ? "PASS" : "FAIL", label);
        if (!ok) ++failures;
    };

    // Case 1: With halation preset (CineStill 800T + Portra Endura)
    spk_params p_800t = base_params("cinestill_800t", "kodak_portra_endura");
    p_800t.halation_active = 1;
    p_800t.halation_halation_amount = 0.20f;
    p_800t.halation_n_bounces = 2;
    p_800t.dir_couplers_active = 1;
    p_800t.dir_amount = 1.0f;
    p_800t.grain_active = 0;
    std::vector<float> out_800t;
    uint64_t h_800t = 0;
    check(render_case(eng, frame, p_800t, &out_800t, &h_800t) &&
          h_800t == kExpectedCinestill800tHalation,
          "cinestill_800t halation matches pre-opt baseline bit-for-bit");

    // Case 2: Clear preset (Portra 400 + Portra Endura)
    spk_params p_clear = base_params("kodak_portra_400", "kodak_portra_endura");
    p_clear.halation_active = 1;
    p_clear.halation_halation_amount = 1.0f;
    p_clear.halation_halation_spatial_scale = 0.7f;
    p_clear.halation_n_bounces = 2;
    p_clear.dir_couplers_active = 1;
    p_clear.dir_amount = 0.30f;
    p_clear.grain_active = 0;
    std::vector<float> out_clear;
    uint64_t h_clear = 0;
    check(render_case(eng, frame, p_clear, &out_clear, &h_clear) &&
          h_clear == kExpectedPortra400Clear,
          "portra400 clear matches pre-opt baseline bit-for-bit");

    // Case 3: No-halation preset: active=0 vs active=1 with amount=0 & scatter=0
    spk_params p_nohal_off = base_params("kodak_portra_400", "kodak_portra_endura");
    p_nohal_off.halation_active = 0;
    p_nohal_off.halation_halation_amount = 0.0f;
    p_nohal_off.dir_couplers_active = 1;
    p_nohal_off.dir_amount = 0.30f;
    p_nohal_off.grain_active = 0;

    spk_params p_nohal_zero = p_nohal_off;
    p_nohal_zero.halation_active = 1;
    p_nohal_zero.halation_halation_amount = 0.0f;
    p_nohal_zero.halation_scatter_amount = 0.0f;

    std::vector<float> out_nohal_off, out_nohal_zero;
    uint64_t h_nohal_off = 0, h_nohal_zero = 0;
    std::string timings_nohal_zero;
    check(render_case(eng, frame, p_nohal_off, &out_nohal_off, &h_nohal_off) &&
          h_nohal_off == kExpectedPortra400NoHal,
          "portra400 no-halation matches pre-opt baseline bit-for-bit");
    check(render_case(eng, frame, p_nohal_zero, &out_nohal_zero, &h_nohal_zero, &timings_nohal_zero) &&
          h_nohal_zero == kExpectedPortra400NoHal,
          "portra400 halation_active=1 amount=0 short-circuits bit-identically");
    check(timings_nohal_zero.find("halation=") == std::string::npos,
          "halation_amount=0 skips STG_HALATION stage completely");

    // Case 4: B&W preset (Tri-X 400 + Multigrade IV RC), couplers off vs amount=0
    spk_params p_bw_off = base_params("kodak_tri_x_400", "ilford_multigrade_iv_rc");
    p_bw_off.halation_active = 0;
    p_bw_off.dir_couplers_active = 0;
    p_bw_off.dir_amount = 0.0f;
    p_bw_off.grain_active = 0;

    spk_params p_bw_zero = p_bw_off;
    p_bw_zero.dir_couplers_active = 1;
    p_bw_zero.dir_amount = 0.0f;

    std::vector<float> out_bw_off, out_bw_zero;
    uint64_t h_bw_off = 0, h_bw_zero = 0;
    check(render_case(eng, frame, p_bw_off, &out_bw_off, &h_bw_off) &&
          h_bw_off == kExpectedTriX400Bw,
          "tri_x_400 bw matches pre-opt baseline bit-for-bit");
    check(render_case(eng, frame, p_bw_zero, &out_bw_zero, &h_bw_zero) &&
          h_bw_zero == kExpectedTriX400Bw,
          "tri_x_400 couplers amount=0 short-circuits bit-identically (0 ULP)");

    // Case 5: Colour stock couplers active=0 vs active=1, amount=0 (and spatial diffusion>0)
    spk_params p_c0_off = p_nohal_off;
    p_c0_off.dir_couplers_active = 0;
    p_c0_off.dir_amount = 0.0f;
    spk_params p_c0_zero = p_c0_off;
    p_c0_zero.dir_couplers_active = 1;
    p_c0_zero.dir_amount = 0.0f;
    p_c0_zero.dir_diffusion_size_um = 20.0f;
    std::vector<float> out_c0_off, out_c0_zero;
    uint64_t h_c0_off = 0, h_c0_zero = 0;
    check(render_case(eng, frame, p_c0_off, &out_c0_off, &h_c0_off) &&
          h_c0_off == kExpectedPortra400NoCouplers,
          "portra400 couplers=0 matches pre-opt baseline bit-for-bit");
    check(render_case(eng, frame, p_c0_zero, &out_c0_zero, &h_c0_zero) &&
          h_c0_zero == kExpectedPortra400NoCouplers,
          "colour couplers amount=0 (even with diffusion>0) short-circuits bit-identically");

    // Case 6: Grain active=1 with particle_area=0 short-circuits bit-identically to grain_active=0
    spk_params p_grain0 = p_nohal_off;
    p_grain0.grain_active = 1;
    p_grain0.grain_particle_area_um2 = 0.0f;
    std::vector<float> out_grain0;
    uint64_t h_grain0 = 0;
    std::string timings_grain0;
    check(render_case(eng, frame, p_grain0, &out_grain0, &h_grain0, &timings_grain0) &&
          h_grain0 == kExpectedPortra400NoHal,
          "grain_particle_area_um2=0 short-circuits bit-identically");
    check(timings_grain0.find("grain=") == std::string::npos,
          "grain_particle_area_um2=0 skips STG_GRAIN stage completely");

    // Case 7: Sanity check halation vs no-halation differ strongly
    double diff_hal_vs_nohal = 0.0;
    bit_identical(out_clear, out_nohal_off, &diff_hal_vs_nohal);
    check(diff_hal_vs_nohal > 1e-3, "synthetic image strongly exercises halation pass");

    spk_engine_destroy(eng);
    return failures == 0 ? 0 : 1;
}

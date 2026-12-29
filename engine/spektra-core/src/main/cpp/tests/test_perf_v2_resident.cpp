/*
 * Spektrafilm for Android — Phase 2 Resident Vulkan GPU Pipeline Quality & Perf Gate.
 * GPLv3. Film modeling powered by spektrafilm.
 *
 * Compares CPU exact reference (gpu_export=0) against the Phase 2 resident Vulkan
 * compute pipeline (gpu_export=1) across:
 *   1. CineStill 800T + Portra Endura (halation ON, DIR couplers ON)
 *   2. Portra 400 Clear + Portra Endura (halation ON, DIR couplers ON)
 *   3. Portra 400 No-Halation + Portra Endura (halation OFF, DIR couplers ON)
 *   4. Tri-X 400 B&W + Multigrade IV RC (halation OFF, DIR couplers OFF)
 *   5. Portra 400 No-Couplers + Portra Endura (halation OFF, DIR couplers OFF)
 *   6. Portra 400 Spatial DIR Diffusion + Scanner Unsharp (0.7, 0.7)
 *   7. 12.6MP (4096x3072, 144MB > 128MB maxStorageBufferRange) stress & seam check
 *
 * Reports per-preset max 8-bit error, max float error, mean float error, PSNR (dB),
 * stage timings, and verifies 8-bit max error <= 1 & PSNR >= 50 dB.
 */
#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <string>
#include <vector>

#include "spektra.h"
#include "gpu/vulkan_compute.h"

namespace {

std::vector<float> make_synthetic_frame(int w, int h) {
    std::vector<float> rgb(static_cast<size_t>(w) * h * 3);
    for (int y = 0; y < h; ++y) {
        const float v = h > 1 ? static_cast<float>(y) / static_cast<float>(h - 1) : 0.0f;
        for (int x = 0; x < w; ++x) {
            const float u = w > 1 ? static_cast<float>(x) / static_cast<float>(w - 1) : 0.0f;
            float r = 0.02f + 0.55f * u + 0.15f * v;
            float g = 0.03f + 0.40f * v + 0.12f * (1.0f - u);
            float b = 0.02f + 0.45f * (1.0f - u) + 0.18f * v;
            // Colour patches scaled by relative coords
            if (v >= 0.08f && v < 0.33f) {
                if (u >= 0.06f && u < 0.28f) { r = 0.65f; g = 0.12f; b = 0.08f; }
                else if (u >= 0.34f && u < 0.56f) { r = 0.10f; g = 0.55f; b = 0.16f; }
                else if (u >= 0.62f && u < 0.84f) { r = 0.09f; g = 0.18f; b = 0.62f; }
            }
            // Bright specular highlight to strongly trigger halation & DIR diffusion
            const float dx = (u - 0.72f) * static_cast<float>(w);
            const float dy = (v - 0.62f) * static_cast<float>(h);
            const float rad = std::max(5.0f, static_cast<float>(std::min(w, h)) * 0.08f);
            if (dx * dx + dy * dy <= rad * rad) {
                r = 5.2f;
                g = 4.6f;
                b = 3.9f;
            }
            const size_t idx = (static_cast<size_t>(y) * w + x) * 3;
            rgb[idx + 0] = r;
            rgb[idx + 1] = g;
            rgb[idx + 2] = b;
        }
    }
    return rgb;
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

struct QualityMetrics {
    int max_8bit_err = 0;
    double max_abs_f32 = 0.0;
    double mean_abs_f32 = 0.0;
    double psnr_db = 999.0;
    size_t nonfinite = 0;
};

QualityMetrics compare_frames(const std::vector<float>& ref, const std::vector<float>& got) {
    QualityMetrics m{};
    const size_t n = std::min(ref.size(), got.size());
    double sum_abs = 0.0;
    double sum_sq = 0.0;
    for (size_t i = 0; i < n; ++i) {
        if (!std::isfinite(got[i])) {
            ++m.nonfinite;
            continue;
        }
        const double a = static_cast<double>(ref[i]);
        const double b = static_cast<double>(got[i]);
        const double d = std::fabs(a - b);
        if (d > m.max_abs_f32) m.max_abs_f32 = d;
        sum_abs += d;
        sum_sq += d * d;
        const int q_ref = std::clamp(static_cast<int>(std::lround(a * 255.0)), 0, 255);
        const int q_got = std::clamp(static_cast<int>(std::lround(b * 255.0)), 0, 255);
        const int e8 = std::abs(q_ref - q_got);
        if (e8 > m.max_8bit_err) m.max_8bit_err = e8;
    }
    m.mean_abs_f32 = n > 0 ? sum_abs / static_cast<double>(n) : 0.0;
    const double mse = n > 0 ? sum_sq / static_cast<double>(n) : 0.0;
    m.psnr_db = mse > 0.0 ? (10.0 * std::log10(1.0 / mse)) : 999.0;
    return m;
}

bool render_frame(spk_engine* eng, const std::vector<float>& src, int w, int h,
                  const spk_params& params, std::vector<float>* out,
                  double* ms_out, std::string* timings_out) {
    spk_image in{const_cast<float*>(src.data()), w, h, SPK_CS_PROPHOTO};
    spk_image o{};
    const auto t0 = std::chrono::steady_clock::now();
    const spk_status st = spk_simulate(eng, &in, &params, &o);
    const double ms = std::chrono::duration<double, std::milli>(
                          std::chrono::steady_clock::now() - t0).count();
    if (ms_out) *ms_out = ms;
    if (st != SPK_OK) {
        std::fprintf(stderr, "spk_simulate failed (%s): %s\n",
                     spk_status_str(st), spk_last_error_message());
        return false;
    }
    if (timings_out) {
        char buf[2048] = {};
        spk_stage_timings(buf, sizeof(buf));
        *timings_out = buf;
    }
    const size_t n = static_cast<size_t>(o.width) * o.height * 3;
    if (out) out->assign(o.data, o.data + n);
    spk_image_free(&o);
    return true;
}

}  // namespace

int main(int argc, char** argv) {
    if (argc < 2) {
        std::fprintf(stderr, "usage: %s <asset_dir> [--full-12mp]\n", argv[0]);
        return 2;
    }
    const bool run_12mp = (argc >= 3 && std::strcmp(argv[2], "--full-12mp") == 0);
    std::printf("Vulkan available: %s\n", spk::gpu::available() ? "YES" : "NO");

    spk_engine* eng = nullptr;
    if (spk_engine_create(argv[1], &eng) != SPK_OK) {
        std::fprintf(stderr, "failed to create engine\n");
        return 2;
    }

    const int w = 256, h = 192;
    const std::vector<float> frame = make_synthetic_frame(w, h);
    int failures = 0;

    auto run_case = [&](const char* name, spk_params p) {
        p.gpu_export = 0;
        p.allow_gpu_scan = 0;
        std::vector<float> ref;
        double cpu_ms = 0.0;
        std::string cpu_timings;
        if (!render_frame(eng, frame, w, h, p, &ref, &cpu_ms, &cpu_timings)) {
            std::printf("[FAIL] %s: CPU reference failed\n", name);
            ++failures;
            return;
        }
        p.gpu_export = 1;
        p.allow_gpu_scan = 1;
        std::vector<float> gpu;
        double gpu_ms = 0.0;
        std::string gpu_timings;
        if (!render_frame(eng, frame, w, h, p, &gpu, &gpu_ms, &gpu_timings)) {
            std::printf("[FAIL] %s: GPU render failed\n", name);
            ++failures;
            return;
        }
        const QualityMetrics m = compare_frames(ref, gpu);
        const bool ok = (m.nonfinite == 0) && (m.max_8bit_err <= 1) && (m.psnr_db >= 50.0);
        std::printf("[%s] %-32s | max8=%d maxF=%.6f meanF=%.7f PSNR=%.2fdB | cpu=%.1fms gpu=%.1fms\n",
                    ok ? "PASS" : "FAIL", name,
                    m.max_8bit_err, m.max_abs_f32, m.mean_abs_f32, m.psnr_db,
                    cpu_ms, gpu_ms);
        std::printf("       timings: %s\n", gpu_timings.c_str());
        if (!ok) ++failures;
    };

    // Case 1: CineStill 800T with halation
    {
        spk_params p = base_params("cinestill_800t", "kodak_portra_endura");
        p.halation_active = 1;
        p.halation_halation_amount = 0.20f;
        p.halation_n_bounces = 2;
        p.dir_couplers_active = 1;
        p.dir_amount = 1.0f;
        p.grain_active = 0;
        run_case("cinestill_800t_halation", p);
    }

    // Case 2: Portra 400 Clear (halation + scatter)
    {
        spk_params p = base_params("kodak_portra_400", "kodak_portra_endura");
        p.halation_active = 1;
        p.halation_halation_amount = 1.0f;
        p.halation_halation_spatial_scale = 0.7f;
        p.halation_n_bounces = 2;
        p.dir_couplers_active = 1;
        p.dir_amount = 0.30f;
        p.grain_active = 0;
        run_case("portra400_clear", p);
    }

    // Case 3: Portra 400 No-Halation
    {
        spk_params p = base_params("kodak_portra_400", "kodak_portra_endura");
        p.halation_active = 0;
        p.halation_halation_amount = 0.0f;
        p.dir_couplers_active = 1;
        p.dir_amount = 0.30f;
        p.grain_active = 0;
        run_case("portra400_no_halation", p);
    }

    // Case 4: Tri-X 400 B&W
    {
        spk_params p = base_params("kodak_tri_x_400", "ilford_multigrade_iv_rc");
        p.halation_active = 0;
        p.dir_couplers_active = 0;
        p.dir_amount = 0.0f;
        p.grain_active = 0;
        run_case("tri_x_400_bw", p);
    }

    // Case 5: Portra 400 No-Couplers
    {
        spk_params p = base_params("kodak_portra_400", "kodak_portra_endura");
        p.halation_active = 0;
        p.dir_couplers_active = 0;
        p.dir_amount = 0.0f;
        p.grain_active = 0;
        run_case("portra400_no_couplers", p);
    }

    // Case 6: Portra 400 Spatial DIR Diffusion + Halation + Scanner Unsharp (0.7, 0.7)
    {
        spk_params p = base_params("kodak_portra_400", "kodak_portra_endura");
        p.halation_active = 1;
        p.halation_halation_amount = 0.6f;
        p.halation_n_bounces = 2;
        p.dir_couplers_active = 1;
        p.dir_amount = 0.8f;
        p.dir_diffusion_size_um = 15.0f;
        p.dir_diffusion_tail_um = 30.0f;
        p.scanner_unsharp[0] = 0.7f;
        p.scanner_unsharp[1] = 0.7f;
        p.grain_active = 0;
        run_case("portra400_spatial_dir_unsharp", p);
    }

    // Case 6b: Forced Mali 128MB-class range cap (256 KiB cap on 589 KiB frame!)
    // Forces EVERY resident stage through multi-chunk descriptor offsets AND
    // Device-Resident Banded Halation/DIR, verifying 0-seam exact parity vs CPU!
    if (spk::gpu::available()) {
        std::printf("\n--- Forced Low maxStorageBufferRange (Chunked + Resident-Banded) Gate ---\n");
        spk::gpu::set_resident_range_cap_for_testing(256ull * 1024ull);
        {
            spk_params p = base_params("cinestill_800t", "kodak_portra_endura");
            p.halation_active = 1;
            p.halation_halation_amount = 0.20f;
            p.halation_n_bounces = 2;
            p.dir_couplers_active = 1;
            p.dir_amount = 1.0f;
            p.grain_active = 0;
            run_case("chunked_800t_halation", p);
        }
        {
            spk_params p = base_params("kodak_portra_400", "kodak_portra_endura");
            p.halation_active = 1;
            p.halation_halation_amount = 0.6f;
            p.halation_n_bounces = 2;
            p.dir_couplers_active = 1;
            p.dir_amount = 0.8f;
            p.dir_diffusion_size_um = 15.0f;
            p.dir_diffusion_tail_um = 30.0f;
            p.scanner_unsharp[0] = 0.7f;
            p.scanner_unsharp[1] = 0.7f;
            p.grain_active = 0;
            run_case("chunked_spatial_dir_unsharp", p);
        }
        spk::gpu::set_resident_range_cap_for_testing(0);
    }

    // Case 7: 12.6MP (4096x3072 = 144MB) full stress + deterministic seam check + 128MB cap check
    if (run_12mp && spk::gpu::available()) {
        std::printf("\n--- 12.6MP (4096x3072, 144MB) Resident Pipeline Benchmark ---\n");
        const int bw = 4096, bh = 3072;
        std::vector<float> big = make_synthetic_frame(bw, bh);

        auto bench_12mp = [&](const char* label, spk_params p, bool check_seam, uint64_t range_cap = 0) {
            spk::gpu::set_resident_range_cap_for_testing(range_cap);
            p.film_format_mm = 36.0f;
            p.gpu_export = 1;
            p.allow_gpu_scan = 1;
            for (int iter = 0; iter < 2; ++iter) {
                std::vector<float> out;
                double ms = 0.0;
                std::string timings;
                const bool ok = render_frame(eng, big, bw, bh, p, &out, &ms, &timings);
                size_t nonfinite = 0;
                double mean_luma = 0.0;
                double max_row_jump = 0.0;
                if (ok) {
                    for (size_t i = 0; i < out.size(); ++i) {
                        if (!std::isfinite(out[i])) ++nonfinite;
                        else mean_luma += out[i];
                    }
                    mean_luma /= static_cast<double>(out.size());
                    const int xchk = bw / 4;
                    for (int y = 1; y < bh; ++y) {
                        const size_t i0 = (static_cast<size_t>(y - 1) * bw + xchk) * 3;
                        const size_t i1 = (static_cast<size_t>(y) * bw + xchk) * 3;
                        for (int c = 0; c < 3; ++c) {
                            const double jmp = std::fabs(out[i1 + c] - out[i0 + c]);
                            if (y > bh / 2 && jmp > max_row_jump) max_row_jump = jmp;
                        }
                    }
                }
                const bool seam_ok = !check_seam || (max_row_jump < 0.01);
                const bool healthy = ok && nonfinite == 0 && mean_luma > 0.05 && mean_luma < 0.95 && seam_ok;
                std::printf("[%s] 12.6MP %-28s iter=%d | wall=%.1fms mean=%.4f maxSeamJump=%.5f\n",
                            healthy ? "PASS" : "FAIL", label, iter, ms, mean_luma, max_row_jump);
                std::printf("       timings: %s\n", timings.c_str());
                if (!healthy) ++failures;
            }
            spk::gpu::set_resident_range_cap_for_testing(0);
        };

        // 12.6MP deterministic seam check under forced 128MB Mali cap (grain OFF)
        {
            spk_params p = base_params("cinestill_800t", "kodak_portra_endura");
            p.halation_active = 1;
            p.halation_halation_amount = 0.25f;
            p.halation_n_bounces = 2;
            p.dir_couplers_active = 1;
            p.dir_amount = 0.8f;
            p.dir_diffusion_size_um = 15.0f;
            p.grain_active = 0;
            p.scanner_unsharp[0] = 0.7f;
            p.scanner_unsharp[1] = 0.7f;
            bench_12mp("800t_128MBcap_seam_check", p, /*check_seam=*/true, 128ull << 20);
        }
        // 12.6MP CineStill 800T full effects (halation + spatial DIR + grain + unsharp)
        {
            spk_params p = base_params("cinestill_800t", "kodak_portra_endura");
            p.halation_active = 1;
            p.halation_halation_amount = 0.25f;
            p.halation_n_bounces = 2;
            p.dir_couplers_active = 1;
            p.dir_amount = 0.8f;
            p.dir_diffusion_size_um = 15.0f;
            p.grain_active = 1;
            p.grain_particle_area_um2 = 0.2f;
            p.scanner_unsharp[0] = 0.7f;
            p.scanner_unsharp[1] = 0.7f;
            bench_12mp("800t_hal_dir_grain_usharp", p, /*check_seam=*/false, 0);
        }
        // 12.6MP Portra 400 No-Halation + Grain
        {
            spk_params p = base_params("kodak_portra_400", "kodak_portra_endura");
            p.halation_active = 0;
            p.dir_couplers_active = 1;
            p.dir_amount = 0.5f;
            p.grain_active = 1;
            p.grain_particle_area_um2 = 0.2f;
            p.scanner_unsharp[0] = 0.7f;
            p.scanner_unsharp[1] = 0.7f;
            bench_12mp("portra400_nohal_grain", p, /*check_seam=*/false, 0);
        }
    }

    spk_engine_destroy(eng);
    return failures == 0 ? 0 : 1;
}

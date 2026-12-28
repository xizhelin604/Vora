// SPDX-FileCopyrightText: 2026 Spektrafilm Android contributors
// SPDX-License-Identifier: GPL-3.0-only
//
// Embedded camera-JPEG extraction. See raw_preview.h for the contract.
#include "raw_preview.h"

#include <algorithm>
#include <cmath>
#include <cstring>
#include <memory>
#include <new>

#if !defined(SFRAW_FORCE_NO_LIBRAW) && defined(__has_include)
#  if __has_include(<libraw/libraw.h>)
#    include "pread_datastream.h"
#    define SFRAW_PREVIEW_HAVE_LIBRAW 1
#  endif
#endif

namespace spectrafilm {

namespace {

bool eligible(const PreviewCandidate& c, int64_t fileSize) {
    if (!c.isJpeg || c.length < 4 || c.length > kMaxEmbeddedPreviewBytes) return false;
    if (c.offset < 0 || fileSize <= 0 || c.offset >= fileSize) return false;
    return static_cast<uint64_t>(c.length) <= static_cast<uint64_t>(fileSize - c.offset);
}

uint32_t longEdge(const PreviewCandidate& c) { return std::max(c.width, c.height); }

}  // namespace

std::vector<int> orderPreviewCandidates(
    const std::vector<PreviewCandidate>& candidates, int64_t fileSize,
    int minLongEdge) {
    std::vector<int> sized;
    std::vector<int> unsized;
    for (size_t i = 0; i < candidates.size(); ++i) {
        const auto& c = candidates[i];
        if (!eligible(c, fileSize)) continue;
        (c.width > 0 && c.height > 0 ? sized : unsized).push_back(static_cast<int>(i));
    }
    const uint32_t want = minLongEdge > 0 ? static_cast<uint32_t>(minLongEdge) : UINT32_MAX;
    // Sharp enough first (smallest such), then the rest largest first.
    std::stable_sort(sized.begin(), sized.end(), [&](int a, int b) {
        const uint32_t ea = longEdge(candidates[a]);
        const uint32_t eb = longEdge(candidates[b]);
        const bool okA = ea >= want;
        const bool okB = eb >= want;
        if (okA != okB) return okA;
        return okA ? ea < eb : ea > eb;
    });
    std::stable_sort(unsized.begin(), unsized.end(), [&](int a, int b) {
        return candidates[a].length > candidates[b].length;
    });
    sized.insert(sized.end(), unsized.begin(), unsized.end());
    return sized;
}

int choosePreviewCandidate(const std::vector<PreviewCandidate>& candidates,
                           int64_t fileSize, int minLongEdge) {
    const auto order = orderPreviewCandidates(candidates, fileSize, minLongEdge);
    return order.empty() ? -1 : order.front();
}

#if defined(SFRAW_PREVIEW_HAVE_LIBRAW)

namespace {

// Fast O(1) header check to skip LibRaw entirely for common non-RAW still images
// (JPEG/PNG/GIF/WebP/BMP/HEIC/AVIF) and trivially truncated files (< 16 bytes).
// Camera RAW containers (TIFF/DNG/CR2/NEF/ARW/ORF/RW2/RAF/CR3 `ftypcrx `...)
// never match these signatures.
bool isObviousNonRawStream(PreadDatastream& stream) {
    if (stream.size() < 16) return true;
    uint8_t h[12]{};
    if (!stream.readAt(0, h, sizeof(h))) return true;
    // JPEG: FF D8 FF
    if (h[0] == 0xFF && h[1] == 0xD8 && h[2] == 0xFF) return true;
    // PNG: 89 50 4E 47 0D 0A 1A 0A
    if (h[0] == 0x89 && h[1] == 0x50 && h[2] == 0x4E && h[3] == 0x47 &&
        h[4] == 0x0D && h[5] == 0x0A && h[6] == 0x1A && h[7] == 0x0A) return true;
    // GIF87a / GIF89a
    if (std::memcmp(h, "GIF87a", 6) == 0 || std::memcmp(h, "GIF89a", 6) == 0) return true;
    // WebP: RIFF....WEBP
    if (std::memcmp(h, "RIFF", 4) == 0 && std::memcmp(h + 8, "WEBP", 4) == 0) return true;
    // BMP: BM
    if (h[0] == 'B' && h[1] == 'M') return true;
    // ISO BMFF non-RAW still image brands (HEIC/HEIF/AVIF; CR3 uses `crx ` and stays allowed).
    if (std::memcmp(h + 4, "ftyp", 4) == 0) {
        const char* brand = reinterpret_cast<const char*>(h + 8);
        if (std::memcmp(brand, "heic", 4) == 0 || std::memcmp(brand, "heix", 4) == 0 ||
            std::memcmp(brand, "hevc", 4) == 0 || std::memcmp(brand, "hevx", 4) == 0 ||
            std::memcmp(brand, "mif1", 4) == 0 || std::memcmp(brand, "msf1", 4) == 0 ||
            std::memcmp(brand, "avif", 4) == 0 || std::memcmp(brand, "avis", 4) == 0) {
            return true;
        }
    }
    return false;
}

}  // namespace

EmbeddedPreview extractEmbeddedPreview(int fd, int minLongEdge) try {
    EmbeddedPreview out;
    PreadDatastream stream(fd);
    if (!stream.valid()) {
        out.status = SFRAW_PREVIEW_INPUT;
        return out;
    }
    if (isObviousNonRawStream(stream)) {
        out.status = stream.ioError() ? SFRAW_PREVIEW_INPUT : SFRAW_PREVIEW_OPEN;
        return out;
    }
    // Heap: LibRaw's object is several hundred KiB, too big for a worker stack.
    auto raw = std::make_unique<LibRaw>();
    // No pixel data is unpacked here; the cap only bounds metadata-side buffers.
    raw->imgdata.rawparams.max_raw_memory_mb = 128;
    const int rc = raw->open_datastream(&stream);
    if (rc != LIBRAW_SUCCESS) {
        out.status = (rc == LIBRAW_UNSUFFICIENT_MEMORY || rc == LIBRAW_TOO_BIG)
            ? SFRAW_PREVIEW_NO_MEMORY
            : (stream.ioError() ? SFRAW_PREVIEW_INPUT : SFRAW_PREVIEW_OPEN);
        return out;
    }
    const auto& list = raw->imgdata.thumbs_list;
    const int count = std::clamp(list.thumbcount, 0, LIBRAW_THUMBNAIL_MAXCOUNT);
    std::vector<PreviewCandidate> candidates;
    candidates.reserve(static_cast<size_t>(count));
    for (int i = 0; i < count; ++i) {
        const auto& item = list.thumblist[i];
        PreviewCandidate c;
        c.isJpeg = item.tformat == LIBRAW_INTERNAL_THUMBNAIL_JPEG;
        c.width = item.twidth;
        c.height = item.theight;
        c.length = item.tlength;
        c.offset = item.toffset;
        candidates.push_back(c);
    }
    const int64_t fileSize = stream.size();
    for (const int index : orderPreviewCandidates(candidates, fileSize, minLongEdge)) {
        const auto& c = candidates[static_cast<size_t>(index)];
        std::vector<uint8_t> bytes(c.length);
        if (!stream.readAt(c.offset, bytes.data(), bytes.size())) {
            if (stream.ioError()) {
                out.status = SFRAW_PREVIEW_INPUT;
                return out;
            }
            continue;
        }
        // SOI + the first marker prefix; anything else is not a baseline JFIF/EXIF JPEG.
        if (bytes[0] != 0xFF || bytes[1] != 0xD8 || bytes[2] != 0xFF) continue;
        out.jpeg = std::move(bytes);
        out.width = c.width;
        out.height = c.height;
        const int flip = raw->imgdata.sizes.flip;
        out.flip = (flip == 3 || flip == 5 || flip == 6) ? flip : 0;
        out.status = SFRAW_PREVIEW_OK;
        return out;
    }
    out.status = SFRAW_PREVIEW_NONE;
    return out;
} catch (const std::bad_alloc&) {
    EmbeddedPreview out;
    out.status = SFRAW_PREVIEW_NO_MEMORY;
    return out;
} catch (...) {
    EmbeddedPreview out;
    out.status = SFRAW_PREVIEW_OPEN;
    return out;
}

namespace {

std::string boundedTrimmedString(const char* src, size_t maxLen) {
    if (src == nullptr || maxLen == 0U) return {};
    const size_t n = strnlen(src, maxLen);
    size_t start = 0U;
    while (start < n && (src[start] == ' ' || src[start] == '\t' || src[start] == '\r' || src[start] == '\n')) {
        ++start;
    }
    size_t end = n;
    while (end > start && (src[end - 1U] == ' ' || src[end - 1U] == '\t' || src[end - 1U] == '\r' || src[end - 1U] == '\n')) {
        --end;
    }
    return std::string(src + start, end - start);
}

}  // namespace

RawMetadata extractRawMetadata(int fd) try {
    RawMetadata out;
    PreadDatastream stream(fd);
    if (!stream.valid() || isObviousNonRawStream(stream)) return out;

    auto raw = std::make_unique<LibRaw>();
    raw->imgdata.rawparams.max_raw_memory_mb = 128;
    const int rc = raw->open_datastream(&stream);
    if (rc != LIBRAW_SUCCESS) return out;

    const auto& idata = raw->imgdata.idata;
    const auto& lens = raw->imgdata.lens;
    const auto& other = raw->imgdata.other;
    const auto& sizes = raw->imgdata.sizes;

    out.make = boundedTrimmedString(idata.make, sizeof(idata.make));
    out.model = boundedTrimmedString(idata.model, sizeof(idata.model));
    out.lensMake = boundedTrimmedString(lens.LensMake, sizeof(lens.LensMake));
    out.lensModel = boundedTrimmedString(lens.Lens, sizeof(lens.Lens));
    if (out.lensModel.empty()) {
        out.lensModel = boundedTrimmedString(lens.makernotes.Lens, sizeof(lens.makernotes.Lens));
    }
    if (std::isfinite(other.focal_len) && other.focal_len > 0.0f) {
        out.focalLengthMm = other.focal_len;
    }
    if (lens.FocalLengthIn35mmFormat > 0) {
        out.equivFocalLength35mm = static_cast<int>(lens.FocalLengthIn35mmFormat);
    }
    if (std::isfinite(other.aperture) && other.aperture > 0.0f) {
        out.aperture = other.aperture;
    }
    if (std::isfinite(other.shutter) && other.shutter > 0.0f) {
        out.exposureTimeSec = static_cast<double>(other.shutter);
    }
    if (std::isfinite(other.iso_speed) && other.iso_speed > 0.0f) {
        out.iso = static_cast<int>(std::lround(other.iso_speed));
    }
    if (other.timestamp > 0) {
        out.timestampSec = static_cast<int64_t>(other.timestamp);
    }
    const int flip = sizes.flip;
    out.flip = (flip == 3 || flip == 5 || flip == 6) ? flip : 0;
    const int w = sizes.iwidth > 0 ? static_cast<int>(sizes.iwidth) : static_cast<int>(sizes.width);
    const int h = sizes.iheight > 0 ? static_cast<int>(sizes.iheight) : static_cast<int>(sizes.height);
    if (out.flip == 5 || out.flip == 6) {
        out.width = h;
        out.height = w;
    } else {
        out.width = w;
        out.height = h;
    }
    out.ok = true;
    return out;
} catch (...) {
    return RawMetadata{};
}

#else  // !SFRAW_PREVIEW_HAVE_LIBRAW

EmbeddedPreview extractEmbeddedPreview(int, int) {
    EmbeddedPreview out;
    out.status = SFRAW_PREVIEW_OPEN;
    return out;
}

RawMetadata extractRawMetadata(int) {
    return RawMetadata{};
}

#endif

}  // namespace spectrafilm

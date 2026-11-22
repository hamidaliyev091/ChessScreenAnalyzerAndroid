#include <jni.h>

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <vector>

#if defined(__ARM_NEON) || defined(__aarch64__)
#include <arm_neon.h>
#define CSA_HAS_NEON 1
#else
#define CSA_HAS_NEON 0
#endif

namespace {

struct ResizeSpan {
    int start;
    int len;
    int weightOffset;
};

struct ResizeTable {
    int dstSize = 0;
    std::vector<ResizeSpan> spans;
    std::vector<float> weights;
};

ResizeTable buildAreaDownsampleTable(int srcSize, int dstSize) {
    ResizeTable tab;
    tab.dstSize = dstSize;
    tab.spans.resize(dstSize);
    const double scale = static_cast<double>(srcSize) / static_cast<double>(dstSize);
    tab.weights.reserve(static_cast<size_t>(dstSize) * (static_cast<size_t>(std::ceil(scale)) + 3));

    for (int d = 0; d < dstSize; ++d) {
        const double f1 = d * scale;
        const double f2 = f1 + scale;
        const int s1 = static_cast<int>(std::ceil(f1));
        const int s2 = static_cast<int>(std::floor(f2));

        const int offset = static_cast<int>(tab.weights.size());
        int start = -1;

        if (s1 - f1 > 1e-3 && s1 - 1 >= 0 && s1 - 1 < srcSize) {
            start = s1 - 1;
            tab.weights.push_back(static_cast<float>((s1 - f1) / scale));
        }
        const int loopStart = std::max(0, s1);
        const int loopEnd = std::min(s2, srcSize);
        if (loopStart < loopEnd && start < 0) {
            start = loopStart;
        }
        for (int s = loopStart; s < loopEnd; ++s) {
            tab.weights.push_back(static_cast<float>(1.0 / scale));
        }
        if (s2 >= 0 && s2 < srcSize && f2 - s2 > 1e-3) {
            if (start < 0) {
                start = s2;
            }
            tab.weights.push_back(static_cast<float>((f2 - s2) / scale));
        }

        const int len = static_cast<int>(tab.weights.size()) - offset;
        if (len <= 0) {
            start = std::clamp(static_cast<int>(std::floor(f1)), 0, srcSize - 1);
            tab.weights.push_back(1.0f);
            tab.spans[d] = ResizeSpan{start, 1, offset};
        } else {
            tab.spans[d] = ResizeSpan{start, len, offset};
        }
    }
    return tab;
}

ResizeTable buildBilinearTable(int srcSize, int dstSize) {
    ResizeTable tab;
    tab.dstSize = dstSize;
    tab.spans.resize(dstSize);
    tab.weights.reserve(static_cast<size_t>(dstSize) * 2);
    const double scale = static_cast<double>(srcSize) / static_cast<double>(dstSize);

    for (int d = 0; d < dstSize; ++d) {
        double sf = (d + 0.5) * scale - 0.5;
        sf = std::clamp(sf, 0.0, static_cast<double>(srcSize - 1));
        const int s0 = static_cast<int>(std::floor(sf));
        const int s1 = std::min(s0 + 1, srcSize - 1);
        const float alpha = static_cast<float>(sf - s0);
        const int offset = static_cast<int>(tab.weights.size());
        if (s0 == s1) {
            tab.weights.push_back(1.0f);
            tab.spans[d] = ResizeSpan{s0, 1, offset};
        } else {
            tab.weights.push_back(1.0f - alpha);
            tab.weights.push_back(alpha);
            tab.spans[d] = ResizeSpan{s0, 2, offset};
        }
    }
    return tab;
}

ResizeTable buildResizeTable(int srcSize, int dstSize) {
    if (srcSize >= dstSize) {
        return buildAreaDownsampleTable(srcSize, dstSize);
    }
    return buildBilinearTable(srcSize, dstSize);
}

inline uint8_t clampRoundToU8(float v) {
    const float r = std::nearbyintf(v);
    if (r <= 0.0f) return 0;
    if (r >= 255.0f) return 255;
    return static_cast<uint8_t>(r);
}

// Resizes strided RGBA or BGR source ROI (cropW x cropH) into contiguous BGR uint8 (dstW x dstH x 3).
void resizeRoiToBgrU8(
    const uint8_t* srcBase,
    int rowStride,
    int pixelStride,
    int cropX,
    int cropY,
    int cropW,
    int cropH,
    bool sourceIsBgr,
    int dstW,
    int dstH,
    std::vector<uint8_t>& outBgr
) {
    outBgr.resize(static_cast<size_t>(dstW) * dstH * 3);
    const int bOff = sourceIsBgr ? 0 : 2;
    const int gOff = 1;
    const int rOff = sourceIsBgr ? 2 : 0;

    if (cropW == dstW && cropH == dstH) {
        for (int y = 0; y < dstH; ++y) {
            const uint8_t* row = srcBase + static_cast<size_t>(cropY + y) * rowStride + static_cast<size_t>(cropX) * pixelStride;
            uint8_t* dst = outBgr.data() + static_cast<size_t>(y) * dstW * 3;
            for (int x = 0; x < dstW; ++x) {
                const uint8_t* px = row + static_cast<size_t>(x) * pixelStride;
                dst[x * 3 + 0] = px[bOff];
                dst[x * 3 + 1] = px[gOff];
                dst[x * 3 + 2] = px[rOff];
            }
        }
        return;
    }

    const ResizeTable wx = buildResizeTable(cropW, dstW);
    const ResizeTable wy = buildResizeTable(cropH, dstH);

    // 4-float aligned intermediate [B, G, R, 0] per horizontal pixel
    std::vector<float> horiz(static_cast<size_t>(cropH) * dstW * 4, 0.0f);

    for (int sy = 0; sy < cropH; ++sy) {
        const uint8_t* srcRow = srcBase + static_cast<size_t>(cropY + sy) * rowStride + static_cast<size_t>(cropX) * pixelStride;
        float* hRow = horiz.data() + static_cast<size_t>(sy) * dstW * 4;
        for (int dx = 0; dx < dstW; ++dx) {
            const ResizeSpan& sp = wx.spans[dx];
            const float* wPtr = wx.weights.data() + sp.weightOffset;
#if CSA_HAS_NEON
            float32x4_t acc = vdupq_n_f32(0.0f);
            for (int k = 0; k < sp.len; ++k) {
                const uint8_t* px = srcRow + static_cast<size_t>(sp.start + k) * pixelStride;
                const float tmp[4] = {
                    static_cast<float>(px[bOff]),
                    static_cast<float>(px[gOff]),
                    static_cast<float>(px[rOff]),
                    0.0f
                };
                acc = vfmaq_n_f32(acc, vld1q_f32(tmp), wPtr[k]);
            }
            vst1q_f32(hRow + static_cast<size_t>(dx) * 4, acc);
#else
            float b = 0.0f, g = 0.0f, r = 0.0f;
            for (int k = 0; k < sp.len; ++k) {
                const uint8_t* px = srcRow + static_cast<size_t>(sp.start + k) * pixelStride;
                const float w = wPtr[k];
                b += static_cast<float>(px[bOff]) * w;
                g += static_cast<float>(px[gOff]) * w;
                r += static_cast<float>(px[rOff]) * w;
            }
            float* dst = hRow + static_cast<size_t>(dx) * 4;
            dst[0] = b;
            dst[1] = g;
            dst[2] = r;
            dst[3] = 0.0f;
#endif
        }
    }

    const size_t hRowStride = static_cast<size_t>(dstW) * 4;
    for (int dy = 0; dy < dstH; ++dy) {
        const ResizeSpan& sp = wy.spans[dy];
        const float* wPtr = wy.weights.data() + sp.weightOffset;
        uint8_t* dstRow = outBgr.data() + static_cast<size_t>(dy) * dstW * 3;
        for (int dx = 0; dx < dstW; ++dx) {
#if CSA_HAS_NEON
            float32x4_t acc = vdupq_n_f32(0.0f);
            for (int k = 0; k < sp.len; ++k) {
                const float* hPx = horiz.data() + static_cast<size_t>(sp.start + k) * hRowStride + static_cast<size_t>(dx) * 4;
                acc = vfmaq_n_f32(acc, vld1q_f32(hPx), wPtr[k]);
            }
            const float32x4_t zero = vdupq_n_f32(0.0f);
            const float32x4_t maxV = vdupq_n_f32(255.0f);
            acc = vminq_f32(vmaxq_f32(vrndnq_f32(acc), zero), maxV);
            float outPx[4];
            vst1q_f32(outPx, acc);
            dstRow[dx * 3 + 0] = static_cast<uint8_t>(outPx[0]);
            dstRow[dx * 3 + 1] = static_cast<uint8_t>(outPx[1]);
            dstRow[dx * 3 + 2] = static_cast<uint8_t>(outPx[2]);
#else
            float b = 0.0f, g = 0.0f, r = 0.0f;
            for (int k = 0; k < sp.len; ++k) {
                const float* hPx = horiz.data() + static_cast<size_t>(sp.start + k) * hRowStride + static_cast<size_t>(dx) * 4;
                const float w = wPtr[k];
                b += hPx[0] * w;
                g += hPx[1] * w;
                r += hPx[2] * w;
            }
            dstRow[dx * 3 + 0] = clampRoundToU8(b);
            dstRow[dx * 3 + 1] = clampRoundToU8(g);
            dstRow[dx * 3 + 2] = clampRoundToU8(r);
#endif
        }
    }
}

void flip800KeepPiecesUpright(const std::vector<uint8_t>& src800, std::vector<uint8_t>& dst800) {
    dst800.resize(800u * 800u * 3u);
    constexpr int cell = 100;
    constexpr int rowBytes = 800 * 3;
    constexpr int cellRowBytes = cell * 3;
    for (int tr = 0; tr < 8; ++tr) {
        const int sr = 7 - tr;
        for (int tc = 0; tc < 8; ++tc) {
            const int sc = 7 - tc;
            for (int iy = 0; iy < cell; ++iy) {
                const uint8_t* sPtr = src800.data() + static_cast<size_t>(sr * cell + iy) * rowBytes + static_cast<size_t>(sc) * cellRowBytes;
                uint8_t* dPtr = dst800.data() + static_cast<size_t>(tr * cell + iy) * rowBytes + static_cast<size_t>(tc) * cellRowBytes;
                std::memcpy(dPtr, sPtr, cellRowBytes);
            }
        }
    }
}

void writeBgr300ToNchwTensor(const std::vector<uint8_t>& bgr300, float* outTensor) {
    constexpr int hw = 300 * 300;
    float* p0 = outTensor;
    float* p1 = outTensor + hw;
    float* p2 = outTensor + 2 * hw;
    for (int i = 0; i < hw; ++i) {
        const uint8_t b = bgr300[static_cast<size_t>(i) * 3 + 0];
        const uint8_t g = bgr300[static_cast<size_t>(i) * 3 + 1];
        const uint8_t r = bgr300[static_cast<size_t>(i) * 3 + 2];
        p0[i] = (static_cast<float>(b) / 127.5f) - 1.0f;
        p1[i] = (static_cast<float>(g) / 127.5f) - 1.0f;
        p2[i] = (static_cast<float>(r) / 127.5f) - 1.0f;
    }
}

inline bool isPointInExcludeRects(int x, int y, const int* rects, int numRects) {
    for (int i = 0; i < numRects; ++i) {
        const int ex = rects[i * 4 + 0];
        const int ey = rects[i * 4 + 1];
        const int ew = rects[i * 4 + 2];
        const int eh = rects[i * 4 + 3];
        if (ew > 0 && eh > 0 && x >= ex && x < ex + ew && y >= ey && y < ey + eh) {
            return true;
        }
    }
    return false;
}

inline void sampleMaskedRgb(
    const uint8_t* base,
    int rowStride,
    int pixelStride,
    int sx,
    int sy,
    bool sourceIsBgr,
    const int* rects,
    int numRects,
    float& outR,
    float& outG,
    float& outB
) {
    if (isPointInExcludeRects(sx, sy, rects, numRects)) {
        outR = 128.0f;
        outG = 128.0f;
        outB = 128.0f;
        return;
    }
    const uint8_t* px = base + static_cast<size_t>(sy) * rowStride + static_cast<size_t>(sx) * pixelStride;
    if (sourceIsBgr) {
        outB = static_cast<float>(px[0]);
        outG = static_cast<float>(px[1]);
        outR = static_cast<float>(px[2]);
    } else {
        outR = static_cast<float>(px[0]);
        outG = static_cast<float>(px[1]);
        outB = static_cast<float>(px[2]);
    }
}

}  // namespace

extern "C" JNIEXPORT jint JNICALL
Java_com_chessscreenanalyzer_android_core_vision_NativeVisionPrep_nativePing(
    JNIEnv*,
    jobject
) {
    return 1;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_chessscreenanalyzer_android_core_vision_NativeVisionPrep_nativePrepareReaderTensor(
    JNIEnv* env,
    jobject,
    jobject rgbaBuffer,
    jint imgWidth,
    jint imgHeight,
    jint rowStride,
    jint pixelStride,
    jint cropX,
    jint cropY,
    jint cropW,
    jint cropH,
    jboolean blackBottomFlip,
    jboolean sourceIsBgr,
    jobject outTensorBuffer
) {
    if (!rgbaBuffer || !outTensorBuffer) return -1;
    if (imgWidth <= 0 || imgHeight <= 0 || pixelStride < 3 || rowStride < imgWidth * pixelStride) return -2;
    if (cropX < 0 || cropY < 0 || cropW < 32 || cropH < 32 ||
        cropX + cropW > imgWidth || cropY + cropH > imgHeight) {
        return -3;
    }

    auto* srcBase = static_cast<const uint8_t*>(env->GetDirectBufferAddress(rgbaBuffer));
    const jlong srcCap = env->GetDirectBufferCapacity(rgbaBuffer);
    auto* outTensor = static_cast<float*>(env->GetDirectBufferAddress(outTensorBuffer));
    const jlong outCap = env->GetDirectBufferCapacity(outTensorBuffer);

    if (!srcBase || !outTensor) return -4;
    const jlong minSrcBytes = static_cast<jlong>(cropY + cropH - 1) * rowStride +
                              static_cast<jlong>(cropX + cropW - 1) * pixelStride + 3;
    if (srcCap < minSrcBytes || outCap < 3LL * 300LL * 300LL) return -5;

    const bool isBgr = (sourceIsBgr == JNI_TRUE);
    std::vector<uint8_t> bgr300;
    if (blackBottomFlip == JNI_TRUE) {
        std::vector<uint8_t> bgr800;
        resizeRoiToBgrU8(srcBase, rowStride, pixelStride, cropX, cropY, cropW, cropH, isBgr, 800, 800, bgr800);
        std::vector<uint8_t> flipped800;
        flip800KeepPiecesUpright(bgr800, flipped800);
        resizeRoiToBgrU8(flipped800.data(), 800 * 3, 3, 0, 0, 800, 800, true, 300, 300, bgr300);
    } else {
        resizeRoiToBgrU8(srcBase, rowStride, pixelStride, cropX, cropY, cropW, cropH, isBgr, 300, 300, bgr300);
    }

    writeBgr300ToNchwTensor(bgr300, outTensor);
    return 0;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_chessscreenanalyzer_android_core_vision_NativeVisionPrep_nativePrepareYoloTensor(
    JNIEnv* env,
    jobject,
    jobject rgbaBuffer,
    jint imgWidth,
    jint imgHeight,
    jint rowStride,
    jint pixelStride,
    jintArray excludeRectsArray,
    jboolean sourceIsBgr,
    jobject outTensorBuffer
) {
    if (!rgbaBuffer || !outTensorBuffer) return -1;
    if (imgWidth < 16 || imgHeight < 16 || pixelStride < 3 || rowStride < imgWidth * pixelStride) return -2;

    auto* srcBase = static_cast<const uint8_t*>(env->GetDirectBufferAddress(rgbaBuffer));
    const jlong srcCap = env->GetDirectBufferCapacity(rgbaBuffer);
    auto* outTensor = static_cast<float*>(env->GetDirectBufferAddress(outTensorBuffer));
    const jlong outCap = env->GetDirectBufferCapacity(outTensorBuffer);

    if (!srcBase || !outTensor) return -4;
    const jlong minSrcBytes = static_cast<jlong>(imgHeight - 1) * rowStride +
                              static_cast<jlong>(imgWidth - 1) * pixelStride + 3;
    if (srcCap < minSrcBytes || outCap < 3LL * 640LL * 640LL) return -5;

    std::vector<int> cleanRects;
    if (excludeRectsArray != nullptr) {
        const jsize len = env->GetArrayLength(excludeRectsArray);
        if (len >= 4) {
            std::vector<int> raw(static_cast<size_t>(len));
            env->GetIntArrayRegion(excludeRectsArray, 0, len, raw.data());
            for (int i = 0; i + 3 < len; i += 4) {
                const int x1 = std::max(0, raw[i]);
                const int y1 = std::max(0, raw[i + 1]);
                const int x2 = std::min<int>(imgWidth, raw[i] + raw[i + 2]);
                const int y2 = std::min<int>(imgHeight, raw[i + 1] + raw[i + 3]);
                if (x2 > x1 && y2 > y1) {
                    cleanRects.push_back(x1);
                    cleanRects.push_back(y1);
                    cleanRects.push_back(x2 - x1);
                    cleanRects.push_back(y2 - y1);
                }
            }
        }
    }
    const int numRects = static_cast<int>(cleanRects.size() / 4);
    const int* rectPtr = numRects > 0 ? cleanRects.data() : nullptr;

    const double scale = std::min(640.0 / static_cast<double>(imgWidth), 640.0 / static_cast<double>(imgHeight));
    const int nw = std::max(1, static_cast<int>(std::nearbyint(imgWidth * scale)));
    const int nh = std::max(1, static_cast<int>(std::nearbyint(imgHeight * scale)));
    const int padLeft = (640 - nw) / 2;
    const int padTop = (640 - nh) / 2;

    constexpr int hw = 640 * 640;
    constexpr float padNorm = 114.0f / 255.0f;
    std::fill_n(outTensor, 3 * hw, padNorm);

    const ResizeTable wx = buildBilinearTable(imgWidth, nw);
    const ResizeTable wy = buildBilinearTable(imgHeight, nh);
    const bool isBgr = (sourceIsBgr == JNI_TRUE);

    float* pR = outTensor;
    float* pG = outTensor + hw;
    float* pB = outTensor + 2 * hw;

    for (int dy = 0; dy < nh; ++dy) {
        const ResizeSpan& spy = wy.spans[dy];
        const float* wyPtr = wy.weights.data() + spy.weightOffset;
        const int outY = padTop + dy;
        const int rowOff = outY * 640 + padLeft;

        for (int dx = 0; dx < nw; ++dx) {
            const ResizeSpan& spx = wx.spans[dx];
            const float* wxPtr = wx.weights.data() + spx.weightOffset;

            float rAcc = 0.0f, gAcc = 0.0f, bAcc = 0.0f;
            for (int ky = 0; ky < spy.len; ++ky) {
                const int sy = spy.start + ky;
                const float wyVal = wyPtr[ky];
                for (int kx = 0; kx < spx.len; ++kx) {
                    const int sx = spx.start + kx;
                    float sr, sg, sb;
                    sampleMaskedRgb(srcBase, rowStride, pixelStride, sx, sy, isBgr, rectPtr, numRects, sr, sg, sb);
                    const float w = wyVal * wxPtr[kx];
                    rAcc += sr * w;
                    gAcc += sg * w;
                    bAcc += sb * w;
                }
            }
            const int outIdx = rowOff + dx;
            pR[outIdx] = static_cast<float>(clampRoundToU8(rAcc)) / 255.0f;
            pG[outIdx] = static_cast<float>(clampRoundToU8(gAcc)) / 255.0f;
            pB[outIdx] = static_cast<float>(clampRoundToU8(bAcc)) / 255.0f;
        }
    }
    return 0;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_chessscreenanalyzer_android_core_vision_NativeVisionPrep_nativeSampleTileGridLuma(
    JNIEnv* env,
    jobject,
    jobject rgbaBuffer,
    jint imgWidth,
    jint imgHeight,
    jint rowStride,
    jint pixelStride,
    jint boardX,
    jint boardY,
    jint boardW,
    jint boardH,
    jboolean sourceIsBgr,
    jintArray outLumas576
) {
    if (!rgbaBuffer || !outLumas576) return -1;
    if (imgWidth <= 0 || imgHeight <= 0 || pixelStride < 3 || rowStride < imgWidth * pixelStride) return -2;
    if (boardW < 8 || boardH < 8) return -3;
    if (env->GetArrayLength(outLumas576) < 576) return -4;

    auto* srcBase = static_cast<const uint8_t*>(env->GetDirectBufferAddress(rgbaBuffer));
    const jlong srcCap = env->GetDirectBufferCapacity(rgbaBuffer);
    if (!srcBase) return -5;
    const jlong minSrcBytes = static_cast<jlong>(imgHeight - 1) * rowStride +
                              static_cast<jlong>(imgWidth - 1) * pixelStride + 3;
    if (srcCap < minSrcBytes) return -6;

    const bool isBgr = (sourceIsBgr == JNI_TRUE);
    const int rOff = isBgr ? 2 : 0;
    const int gOff = 1;
    const int bOff = isBgr ? 0 : 2;

    constexpr double kFracs[3] = {0.25, 0.50, 0.75};
    int lumas[576];
    int idx = 0;

    for (int tileR = 0; tileR < 8; ++tileR) {
        for (int tileC = 0; tileC < 8; ++tileC) {
            for (int syIdx = 0; syIdx < 3; ++syIdx) {
                const int py = std::clamp(
                    boardY + static_cast<int>(((tileR + kFracs[syIdx]) * boardH) / 8.0),
                    0,
                    imgHeight - 1
                );
                const uint8_t* rowPtr = srcBase + static_cast<size_t>(py) * rowStride;
                for (int sxIdx = 0; sxIdx < 3; ++sxIdx) {
                    const int px = std::clamp(
                        boardX + static_cast<int>(((tileC + kFracs[sxIdx]) * boardW) / 8.0),
                        0,
                        imgWidth - 1
                    );
                    const uint8_t* p = rowPtr + static_cast<size_t>(px) * pixelStride;
                    const int luma = (77 * p[rOff] + 150 * p[gOff] + 29 * p[bOff]) >> 8;
                    lumas[idx++] = luma;
                }
            }
        }
    }

    env->SetIntArrayRegion(outLumas576, 0, 576, lumas);
    return 0;
}

/*
 * Copyright 2025-2026 AxionOS
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

#define LOG_TAG "AxionFxLegacy"

#include <algorithm>
#include <cstring>
#include <cstdlib>
#include <cstdint>
#include <new>

#include <hardware/audio_effect.h>
#include <log/log.h>
#include <system/audio.h>

#include "AxionFxEngine.h"
#include "AxionFxParams.h"

static const effect_uuid_t kAxionFxTypeUuid = {
    0x5867be72, 0x4060, 0x4c55, 0xa378, {0xc1, 0xcd, 0xef, 0x3e, 0x13, 0x53}
};

static const effect_uuid_t kAxionFxImplUuid = {
    0xf35cb927, 0xa887, 0x4f3d, 0x847f, {0x77, 0x06, 0x34, 0x48, 0x6d, 0x53}
};

struct AxionFxContext {
    struct effect_interface_s *itfe;
    effect_config_t config;
    axionfx::AxionFxEngine engine;
    bool enabled;
    int32_t sessionId;
};

static void axfx_passthrough(audio_buffer_t *inBuffer, audio_buffer_t *outBuffer,
                             const effect_config_t &config) {
    if (!inBuffer || !outBuffer || inBuffer->raw == outBuffer->raw) return;
    const int channels = audio_channel_count_from_out_mask(config.inputCfg.channels);
    const audio_format_t format =
        static_cast<audio_format_t>(config.inputCfg.format);
    size_t bytesPerSample = audio_bytes_per_sample(format);
    // Unknown/invalid format in the uint8_t field — assume float (AF default).
    if (bytesPerSample == 0) bytesPerSample = sizeof(float);
    const size_t frameBytes =
        bytesPerSample * static_cast<size_t>(std::max(channels, 1));
    memcpy(outBuffer->raw, inBuffer->raw, inBuffer->frameCount * frameBytes);
}

// Recover if DSP ever yields digital silence while input still has energy.
// INSERT_LAST uses a separate out buffer; a mute bug there kills the stream.
static bool axfx_buffer_has_energy(const float *samples, size_t count) {
    constexpr float kEps = 1.0e-7f;
    for (size_t i = 0; i < count; ++i) {
        if (samples[i] > kEps || samples[i] < -kEps) return true;
    }
    return false;
}

static int axfx_process(effect_handle_t self, audio_buffer_t *inBuffer,
                        audio_buffer_t *outBuffer) {
    auto *ctx = reinterpret_cast<AxionFxContext *>(self);
    if (!ctx || !inBuffer || !outBuffer) return -EINVAL;

    const int channels = audio_channel_count_from_out_mask(ctx->config.inputCfg.channels);
    // effect API stores format as uint8_t; PCM values match audio_format_t.
    const audio_format_t format =
        static_cast<audio_format_t>(ctx->config.inputCfg.format);
    const size_t frames = inBuffer->frameCount;

    // Disabled, master off, or non-stereo: never touch samples incorrectly.
    if (!ctx->enabled || !ctx->engine.isMasterEnabled() || channels != 2 || frames == 0) {
        axfx_passthrough(inBuffer, outBuffer, ctx->config);
        return 0;
    }

    if (format == AUDIO_FORMAT_PCM_FLOAT) {
        float *in = inBuffer->f32;
        float *out = outBuffer->f32;
        const size_t samples = frames * 2;
        // Always stage on out — INSERT_LAST often uses distinct in/out pointers.
        if (in != out) {
            memcpy(out, in, samples * sizeof(float));
        }
        const bool hadEnergy = axfx_buffer_has_energy(out, samples);
        ctx->engine.process(out, out, static_cast<int>(samples));
        if (hadEnergy && !axfx_buffer_has_energy(out, samples)) {
            ALOGE("AxionFx: DSP muted buffer (session %d) — forcing passthrough",
                  ctx->sessionId);
            if (in != out) {
                memcpy(out, in, samples * sizeof(float));
            } else {
                // in-place already destroyed; cannot recover this period.
            }
        }
        return 0;
    }

    if (format == AUDIO_FORMAT_PCM_16_BIT) {
        // Convert S16 -> float -> process -> S16 (engine is float-only).
        const size_t samples = frames * 2;
        // Stack buffer for typical mixer periods; fall back to passthrough if huge.
        constexpr size_t kMaxStackSamples = 4096;
        if (samples > kMaxStackSamples) {
            axfx_passthrough(inBuffer, outBuffer, ctx->config);
            return 0;
        }
        float tmp[kMaxStackSamples];
        const int16_t *inS16 = inBuffer->s16;
        for (size_t i = 0; i < samples; ++i) {
            tmp[i] = inS16[i] / 32768.0f;
        }
        const bool hadEnergy = axfx_buffer_has_energy(tmp, samples);
        ctx->engine.process(tmp, tmp, static_cast<int>(samples));
        if (hadEnergy && !axfx_buffer_has_energy(tmp, samples)) {
            ALOGE("AxionFx: DSP muted S16 buffer (session %d) — passthrough",
                  ctx->sessionId);
            axfx_passthrough(inBuffer, outBuffer, ctx->config);
            return 0;
        }
        int16_t *outS16 = outBuffer->s16;
        for (size_t i = 0; i < samples; ++i) {
            float s = tmp[i];
            if (s > 1.0f) s = 1.0f;
            else if (s < -1.0f) s = -1.0f;
            outS16[i] = static_cast<int16_t>(s * 32767.0f);
        }
        return 0;
    }

    // Unsupported format — do not corrupt the stream.
    axfx_passthrough(inBuffer, outBuffer, ctx->config);
    return 0;
}

static int axfx_command(effect_handle_t self, uint32_t cmdCode, uint32_t cmdSize,
                        void *pCmdData, uint32_t *replySize, void *pReplyData) {
    auto *ctx = reinterpret_cast<AxionFxContext *>(self);
    if (!ctx) return -EINVAL;

    switch (cmdCode) {
        case EFFECT_CMD_INIT:
            if (replySize && *replySize >= sizeof(int32_t) && pReplyData) {
                *static_cast<int32_t *>(pReplyData) = 0;
            }
            return 0;

        case EFFECT_CMD_SET_CONFIG: {
            if (cmdSize < sizeof(effect_config_t) || !pCmdData) return -EINVAL;
            memcpy(&ctx->config, pCmdData, sizeof(effect_config_t));
            float sr = static_cast<float>(ctx->config.inputCfg.samplingRate);
            if (sr > 0) ctx->engine.configure(sr);
            if (replySize && *replySize >= sizeof(int32_t) && pReplyData) {
                *static_cast<int32_t *>(pReplyData) = 0;
            }
            return 0;
        }

        case EFFECT_CMD_GET_CONFIG:
            if (replySize && *replySize >= sizeof(effect_config_t) && pReplyData) {
                memcpy(pReplyData, &ctx->config, sizeof(effect_config_t));
            }
            return 0;

        case EFFECT_CMD_RESET:
            // Do not rebuild the whole engine (that mutes lookahead). Soft-reset only.
            return 0;

        case EFFECT_CMD_ENABLE:
            // Do not force engine master on — app prefs own PARAM_MASTER_ENABLE.
            ctx->enabled = true;
            if (replySize && *replySize >= sizeof(int32_t) && pReplyData) {
                *static_cast<int32_t *>(pReplyData) = 0;
            }
            return 0;

        case EFFECT_CMD_DISABLE:
            ctx->enabled = false;
            if (replySize && *replySize >= sizeof(int32_t) && pReplyData) {
                *static_cast<int32_t *>(pReplyData) = 0;
            }
            return 0;

        case EFFECT_CMD_SET_PARAM: {
            if (cmdSize < sizeof(effect_param_t) + 8 || !pCmdData) return -EINVAL;
            auto *param = static_cast<effect_param_t *>(pCmdData);
            if (param->psize < 4 || param->vsize < 4) return -EINVAL;
            int32_t paramId = *reinterpret_cast<int32_t *>(param->data);
            uint32_t valueOffset = (param->psize + 3) & ~3;
            if (paramId == axionfx::PARAM_CONVOLVER_LOAD_IR ||
                paramId == axionfx::PARAM_CONVOLVER_LOAD_IR_DATA) {
                const uint8_t *wavData = reinterpret_cast<const uint8_t *>(
                    param->data + valueOffset);
                ctx->engine.loadIrFromData(wavData, param->vsize);
            } else {
                int32_t value = *reinterpret_cast<int32_t *>(
                    param->data + valueOffset);
                ctx->engine.setParameter(paramId, value);
            }
            if (replySize && *replySize >= sizeof(int32_t) && pReplyData) {
                *static_cast<int32_t *>(pReplyData) = 0;
            }
            return 0;
        }

        case EFFECT_CMD_GET_PARAM: {
            if (cmdSize < sizeof(effect_param_t) + 4 || !pCmdData) return -EINVAL;
            auto *param = static_cast<effect_param_t *>(pCmdData);
            if (param->psize < 4) return -EINVAL;
            int32_t paramId = *reinterpret_cast<int32_t *>(param->data);
            int32_t value = ctx->engine.getParameter(paramId);
            if (replySize && pReplyData) {
                auto *reply = static_cast<effect_param_t *>(pReplyData);
                reply->status = 0;
                reply->psize = 4;
                reply->vsize = 4;
                *reinterpret_cast<int32_t *>(reply->data) = paramId;
                *reinterpret_cast<int32_t *>(
                    reply->data + ((reply->psize + 3) & ~3)) = value;
                *replySize = sizeof(effect_param_t) + 8;
            }
            return 0;
        }

        default:
            return -EINVAL;
    }
}

static void axfx_fill_descriptor(effect_descriptor_t *pDescriptor);

static int axfx_get_descriptor_from_handle(effect_handle_t self,
                                           effect_descriptor_t *pDescriptor) {
    if (!pDescriptor) return -EINVAL;
    axfx_fill_descriptor(pDescriptor);
    return 0;
}

static struct effect_interface_s kAxionFxInterface = {
    axfx_process,
    axfx_command,
    axfx_get_descriptor_from_handle,
    nullptr
};

static int axfx_lib_create(const effect_uuid_t *uuid, int32_t sessionId,
                           int32_t /* ioId */, effect_handle_t *pHandle) {
    if (!uuid || !pHandle) return -EINVAL;
    if (memcmp(uuid, &kAxionFxImplUuid, sizeof(effect_uuid_t)) != 0) return -ENOENT;

    auto *ctx = new (std::nothrow) AxionFxContext();
    if (!ctx) return -ENOMEM;

    ctx->itfe = &kAxionFxInterface;
    memset(&ctx->config, 0, sizeof(effect_config_t));
    ctx->config.inputCfg.samplingRate = 48000;
    ctx->config.inputCfg.channels = AUDIO_CHANNEL_OUT_STEREO;
    ctx->config.inputCfg.format = AUDIO_FORMAT_PCM_FLOAT;
    ctx->config.outputCfg = ctx->config.inputCfg;
    ctx->enabled = false;
    ctx->sessionId = sessionId;
    ctx->engine.configure(48000.0f);

    *pHandle = reinterpret_cast<effect_handle_t>(&ctx->itfe);
    ALOGI("AxionFx: created effect instance for session %d", sessionId);
    return 0;
}

static int axfx_lib_release(effect_handle_t handle) {
    if (!handle) return -EINVAL;
    auto *ctx = reinterpret_cast<AxionFxContext *>(handle);
    delete ctx;
    ALOGI("AxionFx: released effect instance");
    return 0;
}

static void axfx_fill_descriptor(effect_descriptor_t *pDescriptor) {
    pDescriptor->type = kAxionFxTypeUuid;
    pDescriptor->uuid = kAxionFxImplUuid;
    pDescriptor->apiVersion = EFFECT_CONTROL_API_VERSION;
    pDescriptor->flags = EFFECT_FLAG_TYPE_INSERT | EFFECT_FLAG_INSERT_LAST;
    pDescriptor->cpuLoad = 10;
    pDescriptor->memoryUsage = 0;
strncpy(pDescriptor->name, "BMobile FX", sizeof(pDescriptor->name) - 1);
strncpy(pDescriptor->implementor, "BMobile", sizeof(pDescriptor->implementor) - 1);
}

static int axfx_lib_get_descriptor(const effect_uuid_t *uuid,
                                   effect_descriptor_t *pDescriptor) {
    if (!uuid || !pDescriptor) return -EINVAL;
    if (memcmp(uuid, &kAxionFxImplUuid, sizeof(effect_uuid_t)) != 0) return -ENOENT;
    axfx_fill_descriptor(pDescriptor);
    return 0;
}

extern "C" {

__attribute__((visibility("default")))
audio_effect_library_t AUDIO_EFFECT_LIBRARY_INFO_SYM = {
    .tag = AUDIO_EFFECT_LIBRARY_TAG,
    .version = EFFECT_LIBRARY_API_VERSION,
    .name = "BMobile FX",
    .implementor = "BMobile",
    .create_effect = axfx_lib_create,
    .release_effect = axfx_lib_release,
    .get_descriptor = axfx_lib_get_descriptor,
};

}

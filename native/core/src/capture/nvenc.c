// ABI boundary only. nvEncodeAPI.h from FFmpeg/nv-codec-headers n12.1.14.0.
// NVENC is loaded from the system driver, never the working directory.
#include "nvEncodeAPI.h"

typedef struct {
    HMODULE driver;
    NV_ENCODE_API_FUNCTION_LIST api;
    void *session;
    NV_ENC_CONFIG config;
    NV_ENC_INITIALIZE_PARAMS init;
    NV_ENC_REGISTERED_PTR texture;
    NV_ENC_OUTPUT_PTR output;
} Encoder;

void ll_free(Encoder *e) {
    if (!e) return;
    if (e->output) e->api.nvEncDestroyBitstreamBuffer(e->session, e->output);
    if (e->texture) e->api.nvEncUnregisterResource(e->session, e->texture);
    if (e->session) e->api.nvEncDestroyEncoder(e->session);
    if (e->driver) FreeLibrary(e->driver);
    free(e);
}

static void rate_control(Encoder *e, unsigned rate, unsigned fps) {
    e->init.frameRateNum = fps;
    NV_ENC_RC_PARAMS *rc = &e->config.rcParams;
    rc->rateControlMode = NV_ENC_PARAMS_RC_CBR;
    rc->averageBitRate = rc->maxBitRate = rate;
    rc->vbvBufferSize = max(100000, rate * 4 / fps);
    rc->vbvInitialDelay = rc->vbvBufferSize;
}

// Caller owns the handle even on partial initialization failure.
#define TRY(call) do { NVENCSTATUS s = (call); if (s) return s; } while (0)
int ll_open(Encoder **out, void *device, void *texture, unsigned w, unsigned h,
            unsigned rate, unsigned fps, int hevc) {
    Encoder *e = *out = calloc(1, sizeof(Encoder));
    if (!e) return -1;
    e->driver = LoadLibraryExW(L"nvEncodeAPI64.dll", NULL, LOAD_LIBRARY_SEARCH_SYSTEM32);
    if (!e->driver) return -2;
    typedef NVENCSTATUS (NVENCAPI *Create)(NV_ENCODE_API_FUNCTION_LIST *);
    Create create = (Create)GetProcAddress(e->driver, "NvEncodeAPICreateInstance");
    if (!create) return -3;
    e->api.version = NV_ENCODE_API_FUNCTION_LIST_VER;
    TRY(create(&e->api));
    NV_ENC_OPEN_ENCODE_SESSION_EX_PARAMS open = { NV_ENC_OPEN_ENCODE_SESSION_EX_PARAMS_VER };
    open.apiVersion = NVENCAPI_VERSION;
    open.deviceType = NV_ENC_DEVICE_TYPE_DIRECTX;
    open.device = device;
    TRY(e->api.nvEncOpenEncodeSessionEx(&open, &e->session));
    NV_ENC_INITIALIZE_PARAMS *p = &e->init;
    p->version = NV_ENC_INITIALIZE_PARAMS_VER;
    p->encodeGUID = hevc ? NV_ENC_CODEC_HEVC_GUID : NV_ENC_CODEC_H264_GUID;
    p->presetGUID = NV_ENC_PRESET_P3_GUID;
    p->tuningInfo = NV_ENC_TUNING_INFO_ULTRA_LOW_LATENCY;
    p->encodeWidth = p->darWidth = p->maxEncodeWidth = w;
    p->encodeHeight = p->darHeight = p->maxEncodeHeight = h;
    p->frameRateDen = 1;
    p->enablePTD = 1;
    NV_ENC_PRESET_CONFIG preset = { NV_ENC_PRESET_CONFIG_VER };
    preset.presetCfg.version = NV_ENC_CONFIG_VER;
    TRY(e->api.nvEncGetEncodePresetConfigEx(e->session, p->encodeGUID,
        p->presetGUID, p->tuningInfo, &preset));
    e->config = preset.presetCfg;
    p->encodeConfig = &e->config;
    e->config.profileGUID = hevc ? NV_ENC_HEVC_PROFILE_MAIN_GUID : NV_ENC_H264_PROFILE_HIGH_GUID;
    e->config.frameIntervalP = 1;
    e->config.gopLength = NVENC_INFINITE_GOPLENGTH;
    e->config.rcParams.enableLookahead = 0;
    e->config.rcParams.zeroReorderDelay = 1;
    if (hevc) {
        NV_ENC_CONFIG_HEVC *h = &e->config.encodeCodecConfig.hevcConfig;
        h->idrPeriod = NVENC_INFINITE_GOPLENGTH;
        h->repeatSPSPPS = 1;
        h->outputAUD = 1;
    } else {
        NV_ENC_CONFIG_H264 *avc = &e->config.encodeCodecConfig.h264Config;
        avc->idrPeriod = NVENC_INFINITE_GOPLENGTH;
        avc->repeatSPSPPS = 1;
        avc->outputAUD = 1;
    }
    rate_control(e, rate, fps);
    TRY(e->api.nvEncInitializeEncoder(e->session, p));
    NV_ENC_REGISTER_RESOURCE reg = { NV_ENC_REGISTER_RESOURCE_VER };
    reg.resourceType = NV_ENC_INPUT_RESOURCE_TYPE_DIRECTX;
    reg.resourceToRegister = texture;
    reg.width = w;
    reg.height = h;
    reg.bufferFormat = NV_ENC_BUFFER_FORMAT_ARGB;
    TRY(e->api.nvEncRegisterResource(e->session, &reg));
    e->texture = reg.registeredResource;
    NV_ENC_CREATE_BITSTREAM_BUFFER buffer = { NV_ENC_CREATE_BITSTREAM_BUFFER_VER };
    TRY(e->api.nvEncCreateBitstreamBuffer(e->session, &buffer));
    e->output = buffer.bitstreamBuffer;
    return 0;
}

int ll_change(Encoder *e, unsigned rate, unsigned fps, unsigned w, unsigned h) {
    rate_control(e, rate, fps);
    NV_ENC_RECONFIGURE_PARAMS params = { NV_ENC_RECONFIGURE_PARAMS_VER };
    params.forceIDR = params.resetEncoder = (w != e->init.encodeWidth || h != e->init.encodeHeight);
    e->init.encodeWidth = e->init.darWidth = w;
    e->init.encodeHeight = e->init.darHeight = h;
    params.reInitEncodeParams = e->init;
    return e->api.nvEncReconfigureEncoder(e->session, &params);
}

int ll_encode(Encoder *e, unsigned index, int idr, unsigned char *dst,
              unsigned capacity, unsigned *size, int *key) {
    NV_ENC_MAP_INPUT_RESOURCE input = { NV_ENC_MAP_INPUT_RESOURCE_VER };
    input.registeredResource = e->texture;
    TRY(e->api.nvEncMapInputResource(e->session, &input));
    NV_ENC_PIC_PARAMS pic = { NV_ENC_PIC_PARAMS_VER };
    pic.inputBuffer = input.mappedResource;
    pic.bufferFmt = input.mappedBufferFmt;
    pic.inputWidth = e->init.encodeWidth;
    pic.inputHeight = e->init.encodeHeight;
    pic.outputBitstream = e->output;
    pic.pictureStruct = NV_ENC_PIC_STRUCT_FRAME;
    pic.frameIdx = index;
    pic.inputTimeStamp = index;
    if (idr) pic.encodePicFlags = NV_ENC_PIC_FLAG_FORCEIDR | NV_ENC_PIC_FLAG_OUTPUT_SPSPPS;
    NVENCSTATUS status = e->api.nvEncEncodePicture(e->session, &pic);
    if (!status) {
        NV_ENC_LOCK_BITSTREAM bits = { NV_ENC_LOCK_BITSTREAM_VER };
        bits.outputBitstream = e->output;
        status = e->api.nvEncLockBitstream(e->session, &bits);
        if (!status) {
            *size = bits.bitstreamSizeInBytes;
            *key = bits.pictureType == NV_ENC_PIC_TYPE_IDR;
            if (*size && *size <= capacity) memcpy(dst, bits.bitstreamBufferPtr, *size);
            else status = NV_ENC_ERR_NOT_ENOUGH_BUFFER;
            NVENCSTATUS unlock = e->api.nvEncUnlockBitstream(e->session, e->output);
            if (!status) status = unlock;
        }
    }
    NVENCSTATUS unmap = e->api.nvEncUnmapInputResource(e->session, input.mappedResource);
    return status ? status : unmap;
}

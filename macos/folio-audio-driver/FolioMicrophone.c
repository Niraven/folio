#include <CoreAudio/AudioServerPlugIn.h>
#include <CoreAudio/AudioHardware.h>
#include <CoreFoundation/CFPlugInCOM.h>
#include <mach/mach_time.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdbool.h>
#include <string.h>
#include <math.h>

typedef AudioServerPlugInDriverRef Driver;
typedef AudioObjectPropertyAddress Address;
typedef AudioServerPlugInIOCycleInfo Cycle;
enum { Plugin = kAudioObjectPlugInObject, Device = 2, Input = 3, Output = 4,
       Rate = 48000, Period = 512, Capacity = 65536 };
#define UID CFSTR("dev.folio.audio.microphone")
static const AudioStreamBasicDescription format = {
    .mSampleRate = Rate, .mFormatID = kAudioFormatLinearPCM,
    .mFormatFlags = kAudioFormatFlagsNativeFloatPacked,
    .mBytesPerPacket = 8, .mFramesPerPacket = 1, .mBytesPerFrame = 8,
    .mChannelsPerFrame = 2, .mBitsPerChannel = 32
};

// The timestamp and both channels publish together. A wrapped slot, a gap in
// WriteMix, or a read before the first write cannot replay old microphone data.
typedef struct { UInt64 tag; Float32 samples[2]; } Frame;
_Static_assert(sizeof(Frame) == 16 && __atomic_always_lock_free(16, 0), "Requires lock-free stereo slots");
static _Atomic(Frame) ring[Capacity];
static atomic_bool active[2] = { true, true };
static atomic_uint clients, refs;
static pthread_mutex_t lifecycle = PTHREAD_MUTEX_INITIALIZER;
static mach_timebase_info_data_t timebase;
static UInt64 origin;
static AudioServerPlugInHostRef host;
static AudioServerPlugInDriverInterface methods;
static AudioServerPlugInDriverInterface *interface = &methods;

static ULONG retain(void *self) { return atomic_fetch_add(&refs, 1) + 1; }
static ULONG release(void *self) { return atomic_fetch_sub(&refs, 1) - 1; }
static HRESULT query(void *self, REFIID iid, LPVOID *out) {
    if (!out) return E_POINTER;
    *out = NULL;
    CFUUIDRef uuid = CFUUIDCreateFromUUIDBytes(NULL, iid);
    bool ok = CFEqual(uuid, IUnknownUUID) || CFEqual(uuid, kAudioServerPlugInDriverInterfaceUUID);
    CFRelease(uuid);
    if (!ok) return E_NOINTERFACE;
    retain(self);
    *out = self;
    return S_OK;
}

__attribute__((visibility("default")))
void *FolioMicrophoneFactory(CFAllocatorRef allocator, CFUUIDRef type) {
    if (!type || !CFEqual(type, kAudioServerPlugInTypeUUID)) return NULL;
    retain(&interface);
    return &interface;
}

static OSStatus initialize(Driver d, AudioServerPlugInHostRef h) {
    if (mach_timebase_info(&timebase) != KERN_SUCCESS || !timebase.numer || !timebase.denom)
        return kAudioHardwareUnspecifiedError;
    origin = mach_absolute_time();
    host = h;
    return noErr;
}
static OSStatus create(Driver d, CFDictionaryRef desc, const AudioServerPlugInClientInfo *c, AudioObjectID *id) {
    return kAudioHardwareUnsupportedOperationError;
}
static OSStatus destroy(Driver d, AudioObjectID id) { return kAudioHardwareUnsupportedOperationError; }
static OSStatus client(Driver d, AudioObjectID id, const AudioServerPlugInClientInfo *c) {
    return id == Device ? noErr : kAudioHardwareBadDeviceError;
}
static OSStatus change(Driver d, AudioObjectID id, UInt64 action, void *info) {
    return kAudioHardwareUnsupportedOperationError; // No dynamic configurations.
}

// One resolver for discovery, size and read, including empty arrays. CFSTR
// values are immortal; retain only when handing a reference to the caller.
typedef union {
    UInt32 number, ids[2];
    Float64 rate;
    CFStringRef string;
    AudioValueRange range;
    AudioStreamBasicDescription asbd;
    AudioStreamRangedDescription ranged;
    AudioChannelLayout layout;
    AudioBufferList buffers;
} Value;
typedef struct { Value v; UInt32 size; bool string, writable, list; } Property;
static void number(Property *p, UInt32 n) { p->v.number = n; p->size = sizeof(n); }
static void text(Property *p, CFStringRef s) { p->v.string = s; p->size = sizeof(s); p->string = true; }
static void objects(Property *p, UInt32 count, UInt32 first, UInt32 second) {
    p->list = true;
    p->size = count * sizeof(UInt32);
    p->v.ids[0] = first;
    p->v.ids[1] = second;
}
static OSStatus resolve(AudioObjectID id, const Address *a, Property *p) {
    if (id < Plugin || id > Output) return kAudioHardwareBadObjectError;
    if (!a || a->mElement != kAudioObjectPropertyElementMain) return kAudioHardwareUnknownPropertyError;
    *p = (Property){0};
    bool input = a->mScope == kAudioObjectPropertyScopeInput;
    bool output = a->mScope == kAudioObjectPropertyScopeOutput;
    if (!input && !output && a->mScope != kAudioObjectPropertyScopeGlobal) return kAudioHardwareUnknownPropertyError;
    UInt32 key = a->mSelector;
    switch (key) {
    case kAudioObjectPropertyBaseClass: number(p, kAudioObjectClassID); break;
    case kAudioObjectPropertyClass:
        number(p, id == Plugin ? kAudioPlugInClassID : id == Device ? kAudioDeviceClassID : kAudioStreamClassID); break;
    case kAudioObjectPropertyOwner: number(p, id == Plugin ? kAudioObjectUnknown : id == Device ? Plugin : Device); break;
    case kAudioObjectPropertyName:
        text(p, id == Input ? CFSTR("Folio Microphone Input") : id == Output ? CFSTR("Folio Microphone Output") : CFSTR("Folio Microphone")); break;
    case kAudioObjectPropertyManufacturer: text(p, CFSTR("Folio")); break;
    case kAudioObjectPropertyOwnedObjects:
        if (id == Plugin) objects(p, 1, Device, 0);
        else if (id == Device) objects(p, input || output ? 1 : 2, output ? Output : Input, Output);
        break;
    default:
        if (id == Plugin) {
            switch (key) {
            case kAudioPlugInPropertyBundleID: text(p, CFSTR("dev.folio.audio.driver")); break;
            case kAudioPlugInPropertyResourceBundle: text(p, CFSTR("")); break;
            case kAudioPlugInPropertyDeviceList: objects(p, 1, Device, 0); break;
            case kAudioPlugInPropertyBoxList: case kAudioPlugInPropertyClockDeviceList: break;
            case kAudioPlugInPropertyTranslateUIDToDevice:
            case kAudioPlugInPropertyTranslateUIDToBox:
            case kAudioPlugInPropertyTranslateUIDToClockDevice: number(p, kAudioObjectUnknown); break;
            default: return kAudioHardwareUnknownPropertyError;
            }
        } else if (id == Device) {
            switch (key) {
            case kAudioDevicePropertyDeviceUID: text(p, UID); break;
            case kAudioDevicePropertyModelUID: text(p, CFSTR("dev.folio.audio.microphone.model")); break;
            case kAudioDevicePropertyTransportType: number(p, kAudioDeviceTransportTypeVirtual); break;
            case kAudioDevicePropertyRelatedDevices: objects(p, 1, Device, 0); break;
            case kAudioDevicePropertyClockDomain: case kAudioDevicePropertyIsHidden:
            case kAudioDevicePropertyDeviceCanBeDefaultSystemDevice:
            case kAudioDevicePropertyLatency: case kAudioDevicePropertySafetyOffset: number(p, 0); break;
            case kAudioDevicePropertyDeviceCanBeDefaultDevice: number(p, !output); break;
            case kAudioDevicePropertyClockIsStable: case kAudioDevicePropertyDeviceIsAlive: number(p, 1); break;
            case kAudioDevicePropertyClockAlgorithm: number(p, kAudioDeviceClockAlgorithmRaw); break;
            case kAudioDevicePropertyDeviceIsRunning: number(p, atomic_load(&clients) != 0); break;
            case kAudioDevicePropertyZeroTimeStampPeriod: number(p, Period); break;
            case kAudioDevicePropertyStreams: objects(p, input || output ? 1 : 2, output ? Output : Input, Output); break;
            case kAudioDevicePropertyStreamConfiguration:
                p->v.buffers.mNumberBuffers = 1;
                p->v.buffers.mBuffers[0].mNumberChannels = 2;
                p->size = sizeof(AudioBufferList); break;
            case kAudioObjectPropertyControlList: break;
            case kAudioDevicePropertyNominalSampleRate: p->v.rate = Rate; p->size = sizeof(Float64); break;
            case kAudioDevicePropertyAvailableNominalSampleRates:
                p->v.range = (AudioValueRange){Rate, Rate}; p->size = sizeof(AudioValueRange); break;
            case kAudioDevicePropertyPreferredChannelsForStereo: objects(p, 2, 1, 2); break;
            case kAudioDevicePropertyPreferredChannelLayout:
                p->v.layout.mChannelLayoutTag = kAudioChannelLayoutTag_Stereo;
                p->size = offsetof(AudioChannelLayout, mChannelDescriptions); break;
            default: return kAudioHardwareUnknownPropertyError;
            }
        } else {
            switch (key) {
            case kAudioStreamPropertyIsActive: number(p, atomic_load(&active[id-Input])); p->writable = true; break;
            case kAudioStreamPropertyDirection: number(p, id == Input); break;
            case kAudioStreamPropertyTerminalType:
                number(p, id == Input ? kAudioStreamTerminalTypeMicrophone : kAudioStreamTerminalTypeLine); break;
            case kAudioStreamPropertyStartingChannel: number(p, 1); break;
            case kAudioStreamPropertyLatency: number(p, 0); break;
            case kAudioStreamPropertyPhysicalFormat: case kAudioStreamPropertyVirtualFormat:
                p->v.asbd = format; p->size = sizeof(format); break;
            case kAudioStreamPropertyAvailablePhysicalFormats: case kAudioStreamPropertyAvailableVirtualFormats:
                p->v.ranged = (AudioStreamRangedDescription){format, {Rate, Rate}};
                p->size = sizeof(p->v.ranged); break;
            default: return kAudioHardwareUnknownPropertyError;
            }
        }
    }
    return noErr;
}
static Boolean has(Driver d, AudioObjectID id, pid_t pid, const Address *a) {
    Property p;
    return resolve(id, a, &p) == noErr;
}
static OSStatus writable(Driver d, AudioObjectID id, pid_t pid, const Address *a, Boolean *out) {
    Property p;
    OSStatus status = resolve(id, a, &p);
    if (!status) *out = p.writable;
    return status;
}
static OSStatus sizeOf(Driver d, AudioObjectID id, pid_t pid, const Address *a, UInt32 qs, const void *q, UInt32 *out) {
    Property p;
    OSStatus status = resolve(id, a, &p);
    if (!status) *out = p.size;
    return status;
}
static OSStatus get(Driver d, AudioObjectID id, pid_t pid, const Address *a, UInt32 qs, const void *q,
                    UInt32 space, UInt32 *used, void *out) {
    *used = 0;
    Property p;
    OSStatus status = resolve(id, a, &p);
    if (status) return status;
    if (a->mSelector == kAudioPlugInPropertyTranslateUIDToDevice) {
        CFStringRef uid;
        if (!q || qs != sizeof(uid)) return kAudioHardwareBadPropertySizeError;
        memcpy(&uid, q, sizeof(uid));
        if (uid && CFEqual(uid, UID)) p.v.number = Device;
    }
    if (p.list && space < p.size) p.size = space - space % sizeof(UInt32);
    if (space < p.size || (p.size && !out)) return kAudioHardwareBadPropertySizeError;
    if (p.string) CFRetain(p.v.string);
    if (p.size) memcpy(out, &p.v, p.size);
    *used = p.size;
    return noErr;
}
static OSStatus set(Driver d, AudioObjectID id, pid_t pid, const Address *a, UInt32 qs, const void *q,
                    UInt32 size, const void *data) {
    Property p;
    OSStatus status = resolve(id, a, &p);
    if (status) return status;
    if (!p.writable) return kAudioHardwareIllegalOperationError;
    UInt32 enabled;
    if (!data || size != sizeof(enabled)) return kAudioHardwareBadPropertySizeError;
    memcpy(&enabled, data, sizeof(enabled));
    if (atomic_exchange(&active[id-Input], enabled != 0) != (enabled != 0) && host)
        host->PropertiesChanged(host, id, 1, a);
    return noErr;
}

// Only start/stop serialize. Clock and audio callbacks never acquire a mutex.
static OSStatus start(Driver d, AudioObjectID id, UInt32 clientID) {
    if (id != Device) return kAudioHardwareBadDeviceError;
    pthread_mutex_lock(&lifecycle);
    if (!atomic_load(&clients)) {
        for (size_t i = 0; i < Capacity; ++i) atomic_store_explicit(&ring[i], (Frame){0}, memory_order_relaxed);
    }
    atomic_fetch_add(&clients, 1);
    pthread_mutex_unlock(&lifecycle);
    return noErr;
}
static OSStatus stop(Driver d, AudioObjectID id, UInt32 clientID) {
    if (id != Device) return kAudioHardwareBadDeviceError;
    pthread_mutex_lock(&lifecycle);
    bool running = atomic_load(&clients) != 0;
    if (running) atomic_fetch_sub(&clients, 1);
    pthread_mutex_unlock(&lifecycle);
    return running ? noErr : kAudioHardwareIllegalOperationError;
}
static OSStatus timestamp(Driver d, AudioObjectID id, UInt32 clientID, Float64 *sample, UInt64 *ticks, UInt64 *seed) {
    if (id != Device) return kAudioHardwareBadDeviceError;
    // One continuous clock, even across stops. Compute the most recent complete
    // period from the original anchor; never accumulate rounded tick deltas.
    UInt64 elapsed = mach_absolute_time() - origin;
    UInt64 numerator = (UInt64)timebase.numer * Rate;
    UInt64 denominator = (UInt64)timebase.denom * 1000000000ULL;
    UInt64 frames = (__uint128_t)elapsed * numerator / denominator;
    frames -= frames % Period;
    *sample = frames;
    *ticks = origin + (UInt64)((__uint128_t)frames * denominator / numerator);
    *seed = 1;
    return noErr;
}
static OSStatus will(Driver d, AudioObjectID id, UInt32 clientID, UInt32 op, Boolean *yes, Boolean *inPlace) {
    if (id != Device) return kAudioHardwareBadDeviceError;
    *yes = op == kAudioServerPlugInIOOperationReadInput || op == kAudioServerPlugInIOOperationWriteMix;
    *inPlace = true;
    return noErr;
}
static OSStatus boundary(Driver d, AudioObjectID id, UInt32 clientID, UInt32 op, UInt32 count, const Cycle *cycle) {
    return id == Device ? noErr : kAudioHardwareBadDeviceError;
}
static OSStatus process(Driver d, AudioObjectID id, AudioObjectID stream, UInt32 clientID, UInt32 op,
                        UInt32 count, const Cycle *cycle, void *mainBuffer, void *secondary) {
    if (id != Device) return kAudioHardwareBadDeviceError;
    bool read = op == kAudioServerPlugInIOOperationReadInput;
    if (!read && op != kAudioServerPlugInIOOperationWriteMix) return kAudioHardwareUnsupportedOperationError;
    if (stream != (read ? Input : Output)) return kAudioHardwareBadObjectError;
    if (!mainBuffer || !cycle) return kAudioHardwareIllegalOperationError;
    Float64 time = read ? cycle->mInputTime.mSampleTime : cycle->mOutputTime.mSampleTime;
    Float32 *audio = mainBuffer;
    if (!atomic_load(&clients) || !atomic_load(&active[1]) || (read && !atomic_load(&active[0])) ||
        !isfinite(time) || fabs(time) >= 0x1p53) {
        if (read) memset(audio, 0, count * sizeof(Frame) / 2);
        return noErr;
    }
    // HAL has already summed all mixable clients into one WriteMix. Index by
    // device sample time, not a destructive FIFO, so every reader hears it.
    int64_t first = llround(time);
    for (UInt32 i = 0; i < count; ++i, audio += 2) {
        int64_t position = first + i;
        if (position < 0) {
            if (read) audio[0] = audio[1] = 0;
            continue;
        }
        UInt64 tag = (UInt64)position + 1;
        _Atomic(Frame) *slot = &ring[position & (Capacity - 1)];
        if (read) {
            Frame f = atomic_load_explicit(slot, memory_order_relaxed);
            audio[0] = f.tag == tag ? f.samples[0] : 0;
            audio[1] = f.tag == tag ? f.samples[1] : 0;
        } else {
            Frame f = { tag, { audio[0], audio[1] } };
            atomic_store_explicit(slot, f, memory_order_relaxed);
        }
    }
    return noErr;
}
static AudioServerPlugInDriverInterface methods = {
    .QueryInterface = query, .AddRef = retain, .Release = release, .Initialize = initialize,
    .CreateDevice = create, .DestroyDevice = destroy, .AddDeviceClient = client, .RemoveDeviceClient = client,
    .PerformDeviceConfigurationChange = change, .AbortDeviceConfigurationChange = change,
    .HasProperty = has, .IsPropertySettable = writable, .GetPropertyDataSize = sizeOf,
    .GetPropertyData = get, .SetPropertyData = set, .StartIO = start, .StopIO = stop,
    .GetZeroTimeStamp = timestamp, .WillDoIOOperation = will, .BeginIOOperation = boundary,
    .DoIOOperation = process, .EndIOOperation = boundary
};
// Standalone process only. No HAL installation, registration or device access.
#include <dlfcn.h>
#include <CoreAudio/AudioServerPlugIn.h>
#include <CoreFoundation/CFPlugInCOM.h>
#include <assert.h>
#include <mach/mach_time.h>
#include <math.h>
#include <stdio.h>
#include <string.h>
#include <unistd.h>

static AudioServerPlugInDriverRef d;
static AudioServerPlugInHostInterface stub;
static void readProperty(UInt32 id, UInt32 key, UInt32 scope, UInt32 expected, void *out) {
    AudioObjectPropertyAddress a = {key, scope, 0};
    UInt32 size, used;
    assert((*d)->HasProperty(d,id,0,&a));
    assert(!(*d)->GetPropertyDataSize(d,id,0,&a,0,NULL,&size) && size == expected);
    assert(!(*d)->GetPropertyData(d,id,0,&a,0,NULL,size,&used,out) && used == size);
}
static void checkText(UInt32 id, UInt32 key, CFStringRef expected) {
    CFStringRef value;
    readProperty(id,key,kAudioObjectPropertyScopeGlobal,sizeof(value),&value);
    assert(CFEqual(value,expected));
    CFRelease(value);
}
int main(int argc, char **argv) {
    assert(argc == 2);
    void *handle = dlopen(argv[1], RTLD_NOW | RTLD_LOCAL);
    if (!handle) { fprintf(stderr,"%s\n",dlerror()); return 1; }
    void *(*factory)(CFAllocatorRef,CFUUIDRef) = dlsym(handle,"FolioMicrophoneFactory");
    assert(factory && !factory(NULL,IUnknownUUID));
    AudioServerPlugInDriverRef base = factory(NULL,kAudioServerPlugInTypeUUID);
    assert(base && !(*base)->QueryInterface(base,CFUUIDGetUUIDBytes(kAudioServerPlugInDriverInterfaceUUID),(void **)&d));
    assert(!(*d)->Initialize(d,&stub));
    UInt32 dev, streams[2], v;
    UInt32 global = kAudioObjectPropertyScopeGlobal;
    readProperty(kAudioObjectPlugInObject,kAudioPlugInPropertyDeviceList,global,sizeof(dev),&dev);
    checkText(dev,kAudioObjectPropertyName,CFSTR("Folio Microphone"));
    checkText(dev,kAudioObjectPropertyManufacturer,CFSTR("Folio"));
    checkText(dev,kAudioDevicePropertyDeviceUID,CFSTR("dev.folio.audio.microphone"));
    checkText(dev,kAudioDevicePropertyModelUID,CFSTR("dev.folio.audio.microphone.model"));
    readProperty(dev,kAudioDevicePropertyTransportType,global,sizeof(v),&v);
    assert(v == kAudioDeviceTransportTypeVirtual);
    readProperty(dev,kAudioDevicePropertyStreams,global,sizeof(streams),streams);
    for (int i=0;i<2;i++) {
        UInt32 scope = i ? kAudioObjectPropertyScopeOutput : kAudioObjectPropertyScopeInput;
        readProperty(dev,kAudioDevicePropertyDeviceCanBeDefaultDevice,scope,sizeof(v),&v);
        assert(v == (UInt32)!i);
        readProperty(dev,kAudioDevicePropertyDeviceCanBeDefaultSystemDevice,scope,sizeof(v),&v);
        assert(!v);
        readProperty(streams[i],kAudioStreamPropertyDirection,global,sizeof(v),&v);
        assert(v == (UInt32)!i);
        AudioStreamBasicDescription fmt, phys;
        readProperty(streams[i],kAudioStreamPropertyVirtualFormat,global,sizeof(fmt),&fmt);
        readProperty(streams[i],kAudioStreamPropertyPhysicalFormat,global,sizeof(phys),&phys);
        assert(!memcmp(&fmt,&phys,sizeof(fmt)) && fmt.mSampleRate == 48000 && fmt.mChannelsPerFrame == 2);
        assert(fmt.mFormatFlags == kAudioFormatFlagsNativeFloatPacked && fmt.mBytesPerFrame == 8 && fmt.mBitsPerChannel == 32);
    }
    puts("PASS CFPlugIn factory, interface, one Folio device, default scopes, 48 kHz stereo Float32");
    assert(!(*d)->StartIO(d,dev,1) && !(*d)->StartIO(d,dev,2));
    AudioServerPlugInIOCycleInfo c = {0};
    float src[8] = {.25f,-.25f,.5f,-.5f,.75f,-.75f,1,-1}, dst[12], silence[12] = {0};
    c.mInputTime.mSampleTime = c.mOutputTime.mSampleTime = 65534;
    #define READ() assert(!(*d)->DoIOOperation(d,dev,streams[0],2,kAudioServerPlugInIOOperationReadInput,6,&c,dst,NULL))
    memset(dst,0xff,sizeof(dst));
    READ(); assert(!memcmp(dst,silence,sizeof(dst)));
    assert(!(*d)->DoIOOperation(d,dev,streams[1],1,kAudioServerPlugInIOOperationWriteMix,4,&c,src,NULL));
    READ(); assert(!memcmp(dst,src,sizeof(src)) && !memcmp(dst+8,silence,4*sizeof(float)));
    c.mInputTime.mSampleTime += 65536;
    READ(); assert(!memcmp(dst,silence,sizeof(dst)));
    assert(!(*d)->StopIO(d,dev,1));
    readProperty(dev,kAudioDevicePropertyDeviceIsRunning,global,sizeof(v),&v); assert(v);
    assert(!(*d)->StopIO(d,dev,2) && !(*d)->StartIO(d,dev,2));
    c.mInputTime.mSampleTime = 65534;
    READ(); assert(!memcmp(dst,silence,sizeof(dst)));
    puts("PASS no writer, loopback across wrap, partial underrun, stale slot rejection, restart silence");
    Float64 s0,s1;
    UInt64 t0,t1,e0,e1;
    mach_timebase_info_data_t tb;
    mach_timebase_info(&tb);
    assert(!(*d)->GetZeroTimeStamp(d,dev,2,&s0,&t0,&e0));
    usleep(250000);
    assert(!(*d)->GetZeroTimeStamp(d,dev,2,&s1,&t1,&e1));
    double rate = (s1-s0)*1e9*tb.denom/((double)(t1-t0)*tb.numer);
    assert(t1 > t0 && t1 <= mach_absolute_time() && e0 == e1 && fabs(rate-48000) < .1);
    printf("PASS clock %.6f Hz, %.0f frames, %llu ticks, seed %llu\n",rate,s1-s0,t1-t0,e1);
    assert(!(*d)->StopIO(d,dev,2));
    (*d)->Release(d);
    (*base)->Release(base);
    dlclose(handle);
}
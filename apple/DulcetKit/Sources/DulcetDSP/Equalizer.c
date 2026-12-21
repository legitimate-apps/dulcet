#include "DulcetDSP.h"
#include <Accelerate/Accelerate.h>
#include <stdatomic.h>
#include <math.h>
#include <stdbool.h>

enum { bands = 10, rowSize = bands + 1, block = 512, maxChannels = 8 };
static const double centers[] = {32,64,125,250,500,1000,2000,4000,8000,16000};
typedef struct {
    vDSP_biquad_SetupD filter;
    double scale;
} Curve;

struct EQRender {
    int channels, count, current, next, length, remaining;
    double delay[2][maxChannels][2*bands+2];
    double source[block], dry[block], wet[block];
    double limiterGain, releaseStep;
    int releaseFrames;
    Curve curves[];
};

// Evaluate the fitted cascade on the unit circle. Bracket the largest
// peak on a logarithmic grid and refine it between adjacent frequencies.
static double responsePower(const double *c, double w) {
    double x = cos(w), y = sin(w), power = 1;
    for (int k=0; k<bands; k++) {
        const double *p = c+5*k;
        double nr=(p[0]+p[2])*x+p[1], ni=(p[0]-p[2])*y;
        double dr=(1+p[4])*x+p[3], di=(1-p[4])*y;
        power *= (nr*nr+ni*ni)/(dr*dr+di*di);
    }
    return power;
}

// RBJ peaking sections. Fit the cascade, since neighboring skirts contribute
// to the requested gain at each center. Omit centers above Nyquist.
static void design(double rate, const double *target, double *c) {
    double omega[bands], gain[bands] = {0};
    for (int j=0; j<bands; j++) omega[j] = 2*M_PI*centers[j]/rate;
    for (int pass=0; pass<16; pass++) {
        for (int j=0; j<bands; j++) {
            double w = omega[j], a = pow(10, gain[j]/40);
            // Bound bandwidth warping near Nyquist at unusual sample rates.
            double alpha = w < M_PI ? sin(w)*sinh(fmin(2, log(2)*0.5*w/sin(w))) : 0;
            if (!isfinite(alpha)) alpha = 0;
            double norm = 1/(1+alpha/a);
            double *p = c+5*j;
            p[0] = (1+alpha*a)*norm;
            p[1] = p[3] = -2*cos(w)*norm;
            p[2] = (1-alpha*a)*norm;
            p[4] = (1-alpha/a)*norm;
            if (alpha == 0) { p[0]=1; memset(p+1,0,4*sizeof(double)); }
        }
        for (int j=0; j<bands && omega[j]<M_PI; j++) {
            double power = responsePower(c,omega[j]);
            gain[j] += 0.8*(target[j]-10*log10(power));
        }
    }
}

static double headroom(const double *c, double rate, double level, double extraDB) {
    const double ratio = exp2(1.0/48);
    double peak = 1, center = 0;
    for (double w=2*M_PI*8/rate; w<M_PI; w*=ratio) {
        double power = responsePower(c,w);
        if (power > peak) { peak=power; center=w; }
    }
    double lo=center/ratio, hi=fmin(M_PI,center*ratio);
    for (int i=0; center && i<24; i++) {
        double a=(2*lo+hi)/3, b=(lo+2*hi)/3;
        double left=responsePower(c,a), right=responsePower(c,b);
        peak=fmax(peak,fmax(left,right));
        if (left<right) lo=a;
        else hi=b;
    }
    return fmin(1, pow(10,-extraDB/20)/(level*sqrt(peak)));
}

EQRender *EQPrepare(double rate, int channels, float level, const double *values, int count) {
    if (channels<1 || channels>maxChannels || rate<8000 || rate>384000) return NULL;
    EQRender *r=calloc(1,sizeof(*r)+(count+1)*sizeof(Curve));
    if (!r) return NULL;
    r->channels=channels;
    r->length=round(rate*0.05);
    r->count=count;
    r->limiterGain=1;
    r->releaseFrames=round(rate*0.1);
    r->curves[0].scale=1;
    for (int j=1;j<=count;j++) {
        double c[5*bands];
        const double *target=values+(j-1)*rowSize;
        Curve *curve=&r->curves[j];
        bool flat=true;
        for (int k=0;k<bands;k++) flat &= target[k]==0;
        if (flat) { curve->scale=1; continue; }
        design(rate,target,c);
        curve->filter=vDSP_biquad_CreateSetupD(c,bands);
        if (!curve->filter) { EQDestroy(r); return NULL; }
        curve->scale=headroom(c,rate,level,target[bands]);
    }
    return r;
}

void EQDestroy(EQRender *r) {
    if (!r) return;
    for (int i=1;i<=r->count;i++)
        if (r->curves[i].filter) vDSP_biquad_DestroySetupD(r->curves[i].filter);
    free(r);
}

double EQScale(EQRender *r, int index) { return r->curves[index].scale; }

static void processChannel(Curve curve,double *delay,double *source,double *out,int n) {
    if (!curve.filter) { memcpy(out,source,n*sizeof(double)); return; }
    vDSP_vsmulD(source,1,&curve.scale,out,1,n);
    vDSP_biquadD(curve.filter,delay,out,1,out,1,n);
}

// Only the render thread touches delay lines. Finish a fade before
// consuming another selection so rapid taps never jump between states.
void EQProcess(EQRender *r,int selection,AudioBufferList *buffers,int frames) {
    if (!r || selection<0 || selection>r->count) return;
    for (int offset=0;offset<frames;) {
        if (!r->remaining && selection!=r->current) {
            r->next=selection;
            r->remaining=r->length;
            memset(r->delay[1],0,sizeof(r->delay[1]));
        }
        // Off and Flat have no filter. Once the transition finishes,
        // leave every input bit untouched, including full-scale peaks.
        if (!r->remaining && !r->curves[r->current].filter) return;
        int n=MIN(block,frames-offset);
        if (r->remaining) n=MIN(n,r->remaining);
        float *samples[maxChannels];
        int strides[maxChannels];
        int channel=0;
        for (int b=0;b<buffers->mNumberBuffers;b++) {
            AudioBuffer buffer=buffers->mBuffers[b];
            int stride=buffer.mNumberChannels;
            if (!buffer.mData || buffer.mDataByteSize/sizeof(float)<frames*stride) return;
            for (int k=0;k<stride && channel<r->channels;k++,channel++) {
                float *data=(float *)buffer.mData+offset*stride+k;
                samples[channel]=data;
                strides[channel]=stride;
                vDSP_vspdp(data,stride,r->source,1,n);
                processChannel(r->curves[r->current],r->delay[0][channel],r->source,r->dry,n);
                if (r->remaining) {
                    processChannel(r->curves[r->next],r->delay[1][channel],r->source,r->wet,n);
                    for (int i=0;i<n;i++) {
                        double fraction=1-(double)(r->remaining-i-1)/r->length;
                        r->dry[i]+=fraction*(r->wet[i]-r->dry[i]);
                    }
                }
                vDSP_vdpsp(r->dry,1,data,stride,n);
            }
        }
        // One envelope across all channels. Catch the current sample
        // immediately, then return linearly to exact unity in 100 ms.
        const double ceiling=0.9885530946569389; // -0.1 dBFS
        for (int i=0; i<n; i++) {
            double peak=0;
            for (int k=0; k<channel; k++)
                peak=fmax(peak,fabs(samples[k][i*strides[k]]));
            double gain=fmin(1,r->limiterGain+r->releaseStep);
            if (peak*gain>ceiling) {
                gain=ceiling/peak;
                r->releaseStep=(1-gain)/r->releaseFrames;
            }
            r->limiterGain=gain;
            if (gain<1) {
                for (int k=0; k<channel; k++)
                    samples[k][i*strides[k]]*=gain;
            }
        }
        if (r->remaining && !(r->remaining-=n)) {
            r->current=r->next;
            if (!r->curves[r->current].filter) r->limiterGain=1;
            memcpy(r->delay[0],r->delay[1],sizeof(r->delay[0]));
        }
        offset+=n;
    }
}

typedef struct {
    atomic_int selection;
    int count;
    float level;
    EQRender *render;
    double values[];
} Tap;

static void initialize(MTAudioProcessingTapRef tap,void *info,void **storage) { *storage=info; }

static void unprepare(MTAudioProcessingTapRef tap) {
    Tap *t=MTAudioProcessingTapGetStorage(tap);
    EQDestroy(t->render);
    t->render=NULL;
}

static void finalize(MTAudioProcessingTapRef tap) {
    unprepare(tap);
    free(MTAudioProcessingTapGetStorage(tap));
}

static void prepare(MTAudioProcessingTapRef tap,CMItemCount frames,const AudioStreamBasicDescription *format) {
    Tap *t=MTAudioProcessingTapGetStorage(tap);
    unprepare(tap);
    if (format->mFormatID!=kAudioFormatLinearPCM || !(format->mFormatFlags & kAudioFormatFlagIsFloat)
        || format->mBitsPerChannel!=32) return;
    t->render=EQPrepare(format->mSampleRate,format->mChannelsPerFrame,t->level,t->values,t->count);
    if (t->render) t->render->current=atomic_load_explicit(&t->selection,memory_order_relaxed);
}

static void process(MTAudioProcessingTapRef tap,CMItemCount frames,MTAudioProcessingTapFlags flags,
                    AudioBufferList *buffers,CMItemCount *written,MTAudioProcessingTapFlags *result) {
    Tap *t=MTAudioProcessingTapGetStorage(tap);
    if (MTAudioProcessingTapGetSourceAudio(tap,frames,buffers,result,NULL,written)) {
        *written=0;
        return;
    }
    int selection = atomic_load_explicit(&t->selection,memory_order_relaxed);
    EQRender *r = t->render;
    if (!r) return;
    if ((flags | *result) & kMTAudioProcessingTapFlag_StartOfStream) {
        // Enter a song or seek at its own level, with no previous audio history.
        memset(r->delay,0,sizeof(r->delay));
        r->remaining=0;
        r->current=selection;
        r->limiterGain=1;
    }
    EQProcess(r,selection,buffers,(int)*written);
}

MTAudioProcessingTapRef EQTap(const double *values,int count,float level,int initial) {
    size_t size=count*rowSize*sizeof(double);
    Tap *t=calloc(1,sizeof(Tap)+size);
    if (!t) return NULL;
    t->count=count;
    t->level=level;
    atomic_init(&t->selection,initial);
    memcpy(t->values,values,size);
    MTAudioProcessingTapCallbacks callbacks={0};
    callbacks.clientInfo=t;
    callbacks.init=initialize;
    callbacks.finalize=finalize;
    callbacks.prepare=prepare;
    callbacks.unprepare=unprepare;
    callbacks.process=process;
    MTAudioProcessingTapRef tap=NULL;
    if (MTAudioProcessingTapCreate(NULL,&callbacks,kMTAudioProcessingTapCreationFlag_PostEffects,&tap)) free(t);
    return tap;
}

void EQSelect(MTAudioProcessingTapRef tap,int index) {
    Tap *t=MTAudioProcessingTapGetStorage(tap);
    atomic_store_explicit(&t->selection,index,memory_order_relaxed);
}

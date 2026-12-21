#include <MediaToolbox/MediaToolbox.h>

typedef struct EQRender EQRender;
// Each input row contains ten band gains followed by extra attenuation, all in dB.
EQRender *EQPrepare(double rate, int channels, float level, const double *bands, int count);
void EQDestroy(EQRender *render);
void EQProcess(EQRender *render, int selection, AudioBufferList *buffers, int frames);
double EQScale(EQRender *render, int selection);

MTAudioProcessingTapRef EQTap(const double *bands, int count, float level, int initial) CF_RETURNS_RETAINED;
void EQSelect(MTAudioProcessingTapRef tap, int index);

#include <setjmp.h>
#include "options.h"
#include "prot.h"

// The jump target remains entirely within this C shim, on the decoding thread.
static _Thread_local jmp_buf recovery;
void fn_evs_failure(int status) {
    longjmp(recovery, 1);
}

Decoder_State *fn_evs_open(void) {
    Decoder_State *s = calloc(1, sizeof(*s));
    if (!s) return NULL;
    if (setjmp(recovery)) {
        free(s);
        return NULL;
    }
    s->output_Fs = 48000;
    s->Opt_VOIP = 1;
    s->bitstreamformat = VOIP_RTPDUMP;
    s->amrwb_rfc4867_flag = -1;
    init_decoder(s);
    return s;
}

void fn_evs_close(Decoder_State *s) {
    if (!setjmp(recovery)) destroy_decoder(s);
    free(s);
}

// One checked EVS primary frame, TS 26.443 EvsRXlib receive sequence.
int fn_evs_decode(Decoder_State *s, unsigned char *frame, int bytes, int mode, short *pcm) {
    float output[L_FRAME48k] = {0};
    if (setjmp(recovery)) return -1;
    read_indices_from_djb(s, frame, bytes * 8, 0, mode, 1, 0, 0);
    if (s->Opt_AMR_WB || (s->codec_mode != MODE1 && s->codec_mode != MODE2)) return -1;
    int kind = FRAMEMODE_NORMAL;
    if (s->codec_mode == MODE2 && s->bfi != 0) {
        kind = s->bfi == 2 ? FRAMEMODE_FUTURE : FRAMEMODE_MISSING;
    }
    evs_dec(s, output, kind);
    syn_output(output, L_FRAME48k, pcm);
    if (s->ini_frame < MAX_FRAME_COUNTER) ++s->ini_frame;
    return 0;
}

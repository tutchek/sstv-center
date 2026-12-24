/* SSTV Link - overlay app for F4HWN Fusion v8.0.0 (UV-K1 / UV-K5 V3).
 *
 * Licensed under the Apache License, Version 2.0.
 *
 * The radio end of SSTV Center. The SSTV itself lives in the companion (PC or
 * Android); the radio does what has to be exact in time:
 *   RX  the receiver's audio (PA4) sampled at 9.6 kHz by TIM3 + DMA, sent over
 *       the USB-C serial port, and the receiver retuned on request (Doppler);
 *   TX  a stream of tones and picture lines from the companion, buffered here
 *       and played on the BK4829 tone generator against the 48 MHz clock.
 * The wire format is in docs/PROTOCOL.md.
 *
 * The TIM3 / DMA channel 1 / ADC set-up follows KScope-PC's audio blob by
 * dobrishinov (Apache 2.0, https://github.com/dobrishinov/uvk1-kscope): the
 * firmware uses none of them while an app runs, and all are put back.
 */
/* How to read this file: app_main() at the end is the main loop (serial in, audio out, keys, status, screen).
 * Frames from the host go serialPump() -> byteIn() -> handle(). A transmission is doTx() -> transmit(), a loop of
 * its own that never returns to the main one until it is over.
 *
 * Limits to keep in mind: code, constants and g have to fit in 4096 bytes together (build.py prints the size);
 * the firmware runs nothing else meanwhile, so nothing may block for long: the receive ring holds 106 ms, and in
 * a picture a pixel lasts some 300 us. There is no C library, hence memset and memcpy below. */
#include <stdint.h>
#include <stdbool.h>
#include <stddef.h>
#include "../sdk/app_api.h"

#define PROTO        1u
#define PORT         APP_SERIAL_USB

/* ---- frames: A5 5A type len payload crc8(type..payload) ---- */
#define PAY_MAX      58u
enum { R_HELLO = 0x01, R_AUDIO = 0x02, R_STATUS = 0x03, R_CREDIT = 0x04, R_TXDONE = 0x05 };
enum { H_PING = 0x81, H_TUNE = 0x82, H_STREAM = 0x83, H_TXBEGIN = 0x84, H_TXDATA = 0x85,
       H_ABORT = 0x86, H_INFO = 0x87, H_SPEAKER = 0x88, H_VFO = 0x89 };
/* the tone stream */
enum { OP_END = 0, OP_TONE = 1, OP_SCAN = 2 };
/* why a transmission ended (R_TXDONE); 1..3 are the firmware's tx_state codes */
enum { TX_OK = 0, TX_GUARD = 10, TX_KEY = 11, TX_HOST = 12, TX_SILENT = 13,
       TX_UNDERRUN = 14, TX_STREAM = 15, TX_TOOLONG = 16 };

#define BUF          2048u                 /* bytes: RX sample ring or TX fifo, never both */
#define RING         (BUF / 2u)            /* samples: 106 ms */
#define N            36u                   /* samples a frame: 62 bytes, one USB packet */
#define CYC          5000u                 /* 48 MHz / 9.6 kHz */
#define MS(x)        ((x) * 48000u)

#define F1500        15487u                /* REG_71 codes */
#define F1900        19616u

#define SILENCE_MS   1500u                 /* no frame from the host this long: unkey */
#define TX_MAX_S     330u                  /* PD290 is 289 s */
#define ISS_DOWN     14580000u             /* never key the ISS downlink */
#define AF_BEEP      3u                    /* the tone generator to the speaker, as the firmware's 1750 Hz call */

/* ---- PY32F071 ---- */
#define REG(a)          (*(volatile uint32_t *)(a))
#define RCC_APBENR1     REG(0x4002103Cu)
#define SYSCFG_CFGR3    REG(0x40010008u)   /* bits 5:0: DMA channel 1's request, 0 = ADC1 */
#define ADC_SR          REG(0x40012400u)
#define ADC_CR2         REG(0x40012408u)
#define ADC_DR          REG(0x40012450u)
#define DMA             ((volatile uint32_t *)0x40020000u)
#define DMA_IFCR        DMA[1]
#define DMA_CCR1        DMA[2]
#define DMA_CNDTR1      DMA[3]
#define DMA_CPAR1       DMA[4]
#define DMA_CMAR1       DMA[5]
#define TIM3            ((volatile uint32_t *)0x40000400u)
#define TIM3_CR1        TIM3[0]
#define TIM3_CR2        TIM3[1]
#define TIM3_EGR        TIM3[5]
#define TIM3_PSC        TIM3[10]
#define TIM3_ARR        TIM3[11]
#define CR2_CONT        0x00000002u
#define CR2_DMA         0x00000100u
#define CR2_EXTSEL      0x000E0000u
#define CR2_TIM3_TRGO   0x00080000u
#define CR2_EXTTRIG     0x00100000u
#define CR2_SWSTART     0x00400000u
#define CCR_RING        0x000025A1u        /* on, circular, memory counts up, 16 bits, high priority */

enum { ST_IDLE = 0, ST_STREAM = 1, ST_TX = 2 };

/* All the state there is, in one struct: the compiler then reaches it by short offsets, which saves code. */
static struct {
    uint8_t  state, spk, prevKey, redraw;  /* spk: 1 speaker on reception, 2 on transmission */
    uint8_t  pos, len, type, crc;          /* the frame being received */
    uint8_t  host, pct, power, bw;
    uint8_t  begin, abort, seq, lost;      /* requests from the frames */
    uint8_t  running, fill, deaf, pad;     /* deaf: the host takes nothing, during a transmission */
    uint16_t maxS, idx;
    uint16_t rpos, backlog;                /* RX ring, samples */
    uint16_t in, out;                      /* TX fifo, bytes, free running */
    uint16_t credited, late, wrUs;
    const app_api_t *A;
    uint8_t  *buf;
    uint32_t heard, tStatus, tDraw, tKey;  /* ticks_ms */
    uint32_t tuned;                        /* 10 Hz units, 0: the VFO's */
    uint32_t seen, next;                   /* cycles */
    uint32_t cr2, cfgr3, apb1;
    uint8_t  pay[PAY_MAX];
    char     info[18];
} g;

void *memset(void *d, int c, size_t n) { uint8_t *p = d; while (n--) *p++ = (uint8_t)c; return d; }
void *memcpy(void *d, const void *s, size_t n) {
    uint8_t *p = d; const uint8_t *q = s; while (n--) *p++ = *q++; return d;
}

static uint32_t now(void) { return g.A->cycles_48mhz(); }
static uint32_t ms(void)  { return g.A->ticks_ms(); }

static uint8_t crc8(uint8_t c, uint8_t b)
{
    c ^= b;
    for (unsigned i = 0; i < 8u; i++) c = (uint8_t)(c & 0x80u ? ((unsigned)c << 1) ^ 0x07u : (unsigned)c << 1);
    return c;
}
/* Little-endian numbers into and out of frames. */
static uint8_t *p16(uint8_t *o, uint32_t v) { *o++ = (uint8_t)v; *o++ = (uint8_t)(v >> 8); return o; }
static uint8_t *p32(uint8_t *o, uint32_t v) { return p16(p16(o, v), v >> 16); }
static uint32_t g16(const uint8_t *p) { return p[0] | (uint32_t)p[1] << 8; }
static uint32_t g32(const uint8_t *p) { return g16(p) | g16(p + 2) << 16; }

/* f has room for the header, the payload up to end, and the CRC */
static void emit(uint8_t *f, uint8_t type, uint8_t *end)
{
    uint8_t c = 0;
    if (g.deaf) return;
    f[0] = 0xA5u; f[1] = 0x5Au; f[2] = type; f[3] = (uint8_t)(end - f - 4);
    for (const uint8_t *q = f + 2; q < end; q++) c = crc8(c, *q);
    *end++ = c;
    /* RF can jam this direction of USB alone. A write then takes 50 ms, twice a line: on the air one
     * is enough, the companion goes on by the clock. */
    if (!g.A->serial_write(PORT, f, (uint16_t)(end - f)) && g.state == ST_TX) g.deaf = 1;
}

static uint32_t rxFreq(void) { return g.tuned ? g.tuned : g.A->rx_freq(); }

/* 0: may transmit */
static uint8_t txState(void)
{
    const uint32_t f = g.A->tx_freq();
    if (f - (ISS_DOWN - 1000u) <= 2000u) return TX_GUARD;
    return g.A->tx_state();
}

/* What the companion needs to know of this radio, on its request. */
static void hello(void)
{
    const app_api_t *A = g.A;
    uint8_t f[4 + 32 + 1], *o = f + 4;
    *o++ = PROTO; *o++ = VER_MAJOR; *o++ = VER_MINOR; *o++ = A->api_level;
    o = p32(o, rxFreq());
    o = p32(o, A->tx_freq());
    *o++ = txState();
    o = p16(o, g.wrUs);
    o = p16(o, BUF);
    A->my_call((char *)o, 11);
    emit(f, R_HELLO, o + 11);
}
/* Four times a second, and the sign that the app still runs. */
static void status(void)
{
    const app_api_t *A = g.A;
    uint8_t f[4 + 16 + 1], *o = f + 4;
    *o++ = g.state;
    o = p16(o, (uint32_t)(int32_t)A->rssi_dbm());
    o = p32(o, rxFreq());
    o = p32(o, A->tx_freq());
    *o++ = txState();
    *o++ = g.lost;
    *o++ = g.spk;
    emit(f, R_STATUS, o);
}
/* How far the tone stream was played: the companion may send that much more, and measures our clock by it. */
static void credit(void)
{
    uint8_t f[4 + 4 + 1];
    g.credited = g.out;
    emit(f, R_CREDIT, p16(p16(f + 4, g.out), g.late));
}

/* the speaker as g.spk says */
static void sound(void)
{
    const app_api_t *A = g.A;
    unsigned on = g.spk & 1u, af = APP_AF_FM;
    if (g.state == ST_TX) { on = g.spk & 2u; af = on ? AF_BEEP : APP_AF_MUTE; }
    A->set_af((uint8_t)af);
    A->audio_path(on);
    g.redraw = 1;
}
/* cfg_save writes nothing while the PA is on: the firmware waits for the end */
static void setSound(unsigned v) { g.spk = v & 3u; g.A->cfg_save(&g.spk, 1); sound(); }

/* Retunes the receiver only (Doppler), past the firmware: the VFO and the transmit frequency stay. f = 0: back to the VFO. */
static void tune(uint32_t f, uint8_t bw)
{
    const app_api_t *A = g.A;
    const bool vfo = !f;                   /* 0: back to the VFO */
    if (vfo) f = A->rx_freq();
    if (f < 1800000u || f > 130000000u) return;
    const uint32_t old = rxFreq();
    if (bw != g.bw && bw <= 2u) { g.bw = bw; A->radio_ctl(APP_RADIO_FILTER, bw, NULL); }
    if ((f < 28000000u) != (old < 28000000u)) A->radio_ctl(APP_RADIO_RX_PATH, f, NULL);
    /* The PLL takes the two halves in place; REG_30 is only cycled for a real
     * move (VCO calibration): it would blank the audio at every Doppler step. */
    A->bk_write(0x38u, (uint16_t)f);
    A->bk_write(0x39u, (uint16_t)(f >> 16));
    const uint32_t d = f > old ? f - old : old - f;
    if (d > 5000u) {
        const uint16_t c = A->bk_read(0x30u);
        A->bk_write(0x30u, 0);
        A->bk_write(0x30u, c);
        g.redraw = 1;
    }
    g.tuned = vfo ? 0 : f;
}

/* The VFO itself, simplex FM without tones: the loader sets it once the app has
 * returned, as the keypad would (band limits, TX locks and power calibration
 * included), and then starts the app again. */
static void setVfo(uint32_t f)
{
    const app_api_t *A = g.A;
    app_beam_channel_t c;
    A->beam_get(&c);
    c.rx_frequency = f;
    c.tx_offset_frequency = 0;
    c.tx_offset_direction = 0;
    c.rx_code = c.tx_code = c.rx_codetype = c.tx_codetype = 0;
    c.modulation = 0;
    c.frequency_reverse = 0;
    c.name[0] = 0;
    if (A->handoff("SSTV Link", NULL, 0) && A->vfo_stage(&c)) g.running = 0;
    else A->handoff("", NULL, 0);          /* out of range: stay */
}

/* ---- RX audio ---- */
/* Lets a conversion under way end and forgets its result. */
static void adcClean(void)
{
    for (volatile unsigned i = 0; i < 100u; i++) {}
    (void)ADC_DR;
    ADC_SR = 0;
    DMA_IFCR = 0x0Fu;
}
/* TIM3 starts a conversion every 5000 cycles (9.6 kHz), DMA puts the samples round the ring: no code runs for a sample. */
static void streamStart(void)
{
    if (g.state != ST_IDLE) return;
    g.A->af_capture_open();
    adcClean();
    g.cr2 = ADC_CR2; g.cfgr3 = SYSCFG_CFGR3; g.apb1 = RCC_APBENR1;
    RCC_APBENR1 = g.apb1 | 2u;
    SYSCFG_CFGR3 = g.cfgr3 & ~0x3Fu;
    DMA_CCR1 = 0;
    DMA_CPAR1 = 0x40012450u;
    DMA_CMAR1 = (uint32_t)(uintptr_t)g.buf;
    DMA_CNDTR1 = RING;
    DMA_CCR1 = CCR_RING;
    ADC_CR2 = (g.cr2 & ~(CR2_EXTSEL | CR2_SWSTART | CR2_CONT)) | CR2_TIM3_TRGO | CR2_EXTTRIG | CR2_DMA;
    TIM3_CR1 = 0;
    TIM3_PSC = 0;
    TIM3_ARR = CYC - 1u;
    TIM3_CR2 = 0x20u;                      /* TRGO at every update */
    TIM3_EGR = 1u;
    TIM3_CR1 = 1u;
    g.rpos = g.backlog = 0;
    g.fill = 1;
    g.seen = now();
    g.state = ST_STREAM;
    g.redraw = 1;
}
static void streamStop(void)
{
    if (g.state != ST_STREAM) return;
    TIM3_CR1 = 0;
    adcClean();
    DMA_CCR1 = 0;
    ADC_CR2 = g.cr2 & ~CR2_SWSTART;
    adcClean();
    SYSCFG_CFGR3 = g.cfgr3;
    RCC_APBENR1 = g.apb1;
    g.A->af_capture_close();
    g.state = ST_IDLE;
    g.redraw = 1;
}
/* Whole frames out of the ring. The ring cannot tell that it ran over, the
 * clock can: then what it held is dropped and the index moves by the time
 * gone, so the companion keeps the picture's time base. */
static void streamPump(void)
{
    const uint16_t *const ring = (const uint16_t *)(void *)g.buf;
    uint8_t f[4 + 3 + N / 2u * 3u + 1u];
    if (g.state != ST_STREAM) return;
    for (;;) {
        const unsigned w = (RING - DMA_CNDTR1) & (RING - 1u);
        const uint32_t t = now();
        uint32_t gone = t - g.seen;
        unsigned r = g.rpos;
        const unsigned have = (w - r) & (RING - 1u);
        g.seen = t;
        if (gone >= (RING - 16u - g.backlog) * CYC) {
            unsigned i = g.idx + g.backlog;
            while (gone >= CYC) { gone -= CYC; i++; }
            g.idx = (uint16_t)i;
            g.rpos = (uint16_t)w; g.backlog = 0; g.fill = 1; g.lost++;
            return;
        }
        g.backlog = (uint16_t)have;
        if (have < N) return;
        uint8_t *o = p16(f + 4, g.idx);
        *o++ = g.fill;                     /* 1: does not follow the previous frame */
        for (unsigned i = 0; i < N / 2u; i++) {
            const unsigned a = ring[r] & 0x0FFFu; r = (r + 1u) & (RING - 1u);
            const unsigned b = ring[r] & 0x0FFFu; r = (r + 1u) & (RING - 1u);
            *o++ = (uint8_t)a; *o++ = (uint8_t)((a >> 8) | (b << 4)); *o++ = (uint8_t)(b >> 4);
        }
        g.rpos = (uint16_t)r; g.backlog = (uint16_t)(have - N);
        g.idx = (uint16_t)(g.idx + N);
        g.fill = 0;
        emit(f, R_AUDIO, o);
    }
}

/* ---- frames from the host ---- */
/* A whole frame with a good CRC is in g.type, g.len and g.pay. */
static void handle(void)
{
    const uint8_t *p = g.pay;
    const unsigned n = g.len;
    g.heard = ms();
    if (!g.host) { g.host = 1; g.redraw = 1; }
    switch (g.type) {
    case H_PING:
        if (n && p[0]) hello();
        break;
    case H_TUNE:
        if (n >= 5u && g.state != ST_TX) tune(g32(p), p[4]);
        break;
    case H_STREAM:
        if (n && p[0]) streamStart(); else streamStop();
        break;
    case H_TXBEGIN:
        if (n >= 3u && g.state != ST_TX) { g.power = p[0]; g.maxS = (uint16_t)g16(p + 1); g.begin = 1; }
        break;
    case H_TXDATA: {
        if (g.state != ST_TX || !n) break;
        if (p[0] != g.seq || (uint16_t)(g.in - g.out) + n - 1u > BUF) { g.abort = TX_STREAM; break; }
        g.seq++;
        for (unsigned i = 1; i < n; i++) g.buf[g.in++ & (BUF - 1u)] = p[i];
        break;
    }
    case H_ABORT:
        g.abort = TX_HOST;
        break;
    case H_INFO:
        if (!n) break;
        g.pct = p[0] > 100u ? 100u : p[0];
        memset(g.info, 0, sizeof g.info);
        for (unsigned i = 1; i < n && i < sizeof g.info; i++)
            g.info[i - 1u] = (char)(p[i] >= 32u && p[i] < 127u ? p[i] : '?');
        g.redraw = 1;
        break;
    case H_SPEAKER:
        if (n) setSound(p[0]);
        break;
    case H_VFO:
        if (n >= 4u && g.state != ST_TX) setVfo(g32(p));
        break;
    default:
        break;
    }
}
/* g.pos: 0 and 1 the mark A5 5A, 2 type, 3 length, from 4 on the payload and the CRC. */
static void byteIn(uint8_t b)
{
    switch (g.pos) {
    case 0: if (b == 0xA5u) g.pos = 1; return;
    case 1: g.pos = b == 0x5Au ? 2u : b == 0xA5u ? 1u : 0u; return;
    case 2: g.type = b; g.crc = crc8(0, b); g.pos = 3; return;
    case 3:
        if (b > PAY_MAX) { g.pos = 0; return; }
        g.len = b; g.crc = crc8(g.crc, b); g.pos = 4; return;
    default: break;
    }
    if (g.pos - 4u < g.len) { g.pay[g.pos - 4u] = b; g.crc = crc8(g.crc, b); g.pos++; return; }
    g.pos = 0;
    if (g.crc == b) handle();
    else if (g.state == ST_TX) g.abort = TX_STREAM;
}
/* Called from every waiting loop too: the USB ring holds 256 bytes and the firmware drops all of it when it runs over. */
static void serialPump(void)
{
    uint8_t b[16];
    const unsigned n = g.A->serial_read(PORT, b, sizeof b);
    for (unsigned i = 0; i < n; i++) byteIn(b[i]);
}

/* ---- screen ---- */
static void bar(void)
{
    uint8_t *p = g.A->fb[5];
    const unsigned w = (g.pct * 5u) >> 2;  /* 0..125 */
    for (unsigned x = 0; x < 128u; x++) p[x] = x == 0u || x == 127u ? 0x7Eu : x <= w ? 0x7Eu : 0x42u;
}
static void label(void)
{
    const app_api_t *A = g.A;
    memset(A->fb[6], 0, 128);
    A->print_tiny(g.state == ST_TX ? g.spk & 2u ? "3 MON ON" : "3 MON OFF" : g.spk & 1u ? "3 SPK ON" : "3 SPK OFF", 2, 50, false, true);
    A->print_tiny("EXIT", 50, 50, false, true);
}
static void draw(void)
{
    const app_api_t *A = g.A;
    A->display_clear();
    A->status_clear();
    A->print_tiny("SSTV LINK", 2, 1, true, true);
    A->draw_battery();
    A->print_bold(g.state == ST_TX ? "TX" : g.state == ST_STREAM ? "RX > USB" :
                  g.host ? "USB OK" : "NO COMPANION", 0, 0, 0);
    A->draw_frequency(g.state == ST_TX ? A->tx_freq() : rxFreq(), 8, 1);
    A->print_normal(g.info, 0, 127, 4);
    if (g.pct) bar();
    label();
}

/* ---- TX ---- */
/* The companion fell silent or something asked for the end. */
static bool txBad(void)
{
    if (!g.abort && ms() - g.heard > SILENCE_MS) g.abort = TX_SILENT;
    return g.abort != 0;
}
/* n bytes in the fifo; the stream may run late by 50 ms at most */
static bool need(unsigned n)
{
    while ((uint16_t)(g.in - g.out) < n) {
        serialPump();
        if (txBad()) return false;
        if ((int32_t)(now() - g.next) > (int32_t)MS(50)) { g.abort = TX_UNDERRUN; return false; }
    }
    return true;
}
static uint8_t take(void) { return g.buf[g.out++ & (BUF - 1u)]; }
static void waitNext(void) { while ((int32_t)(now() - g.next) < 0) serialPump(); }

/* Fills the fifo, keys up and plays the tone stream. g.next is when the next tone is due: always the previous time plus
 * the duration, never "now" plus it, so a delay does not add up. Returns why it ended. */
static uint8_t transmit(void)
{
    const app_api_t *A = g.A;
    uint8_t no = txState(), h[6];
    if (no) return no;
    g.in = g.out = g.credited = g.late = 0;
    g.seq = g.abort = 0;
    g.state = ST_TX;
    g.pct = 0;
    draw(); A->blit_page(0); A->blit_page(8);
    credit();                              /* the host may send */
    uint32_t t0 = ms();
    while ((uint16_t)(g.in - g.out) < 1024u) {
        serialPump();
        if (txBad()) return g.abort;
        if (ms() - t0 > 2000u) return TX_UNDERRUN;
    }
    if (g.power <= 7u) A->tx_power(g.power);
    A->tx_set_params();
    A->bk_write(0x51u, 0);                 /* no CTCSS / DCS under the picture */
    A->tx_tone(1900);
    {   /* Red LED on, the receive one off; tx_end rewrites both. The register also switches the PA and
         * the LNAs, so it is left alone unless it reads as the firmware always sets it (0x90xx). */
        const uint32_t v = A->bk_read(0x33u);
        if (v >> 8 == 0x90u) A->bk_write(0x33u, (uint16_t)((v & ~2u) | 1u));
    }
    sound();
    uint16_t cur = F1900;
    const uint32_t limit = (g.maxS && g.maxS < TX_MAX_S ? g.maxS : TX_MAX_S) * 1000u;
    uint8_t shown = 0;
    t0 = ms();
    g.next = now();
    while (need(1)) {
        const uint8_t op = take();
        if (op == OP_END) break;
        if (op > OP_SCAN) { g.abort = TX_STREAM; break; }
        if (!need(6)) break;
        for (unsigned i = 0; i < 6u; i++) h[i] = take();
        const uint32_t dur = g32(h + 2);
        if (op == OP_TONE) {
            const uint16_t code = (uint16_t)g16(h);
            waitNext();
            if (code != cur) { A->bk_write(0x71u, code); cur = code; }
            g.next += dur;
            if (dur >= MS(4)) {            /* a sync: the slow work */
                const uint8_t k = A->get_key();
                if (k == APP_KEY_EXIT) g.abort = TX_KEY;
                else if (k == APP_KEY_3 && k != g.prevKey) setSound(g.spk ^ 2u);
                g.prevKey = k;
                if (g.out != g.credited) credit();
                if (dur >= MS(8)) {        /* one page at a time */
                    if (g.pct != shown) { shown = g.pct; bar(); A->blit_page(6); }
                    else if (g.redraw) { g.redraw = 0; label(); A->blit_page(7); }
                }
                if (ms() - t0 > limit) g.abort = TX_TOOLONG;
                if (txBad()) break;
            }
        } else {                           /* count pixels over dur, each edge exact */
            const uint32_t count = g16(h);
            if (!count) { g.abort = TX_STREAM; break; }
            const uint64_t qr = A->uidivmod(dur, count);
            const uint32_t step = (uint32_t)qr, rem = (uint32_t)(qr >> 32);
            uint32_t e = 0;
            for (uint32_t i = 0; i < count; i++) {
                if (!need(1)) goto out;
                const uint16_t code = (uint16_t)(F1500 + ((take() * 8291u) >> 8));
                waitNext();
                g.next += step;
                e += rem;
                if (e >= count) { e -= count; g.next++; }
                if ((int32_t)(now() - g.next) >= 0) { g.late++; continue; }   /* its time is over */
                if (code != cur) { A->bk_write(0x71u, code); cur = code; }
            }
        }
    }
    if (!g.abort) waitNext();              /* the last tone plays out */
out:
    A->tx_mute(true);
    A->tx_end();
    return g.abort;
}
/* A transmission with what is around it: reception stopped before and started again after, the result told. */
static void doTx(void)
{
    const uint8_t was = g.state;
    const uint32_t f = g.tuned;
    const uint8_t bw = g.bw;
    uint8_t d[4 + 3 + 1];
    g.begin = 0;
    streamStop();
    d[4] = transmit();
    g.state = ST_IDLE;
    g.deaf = 0;
    sound();
    g.abort = 0;
    g.pct = 0;
    emit(d, R_TXDONE, p16(d + 5, g.late));
    if (f) {                               /* tx_end went back to the VFO */
        g.tuned = 0; g.bw = 0xFFu;
        tune(f, bw);
    }
    if (was == ST_STREAM) streamStart();
    g.redraw = 1;
}

/* Outside a transmission; during one the keys are read in transmit(). */
static void keys(void)
{
    const app_api_t *A = g.A;
    const uint8_t k = A->get_key();
    if (k == g.prevKey) return;
    g.prevKey = k;
    if (k == APP_KEY_INVALID || k == APP_KEY_PTT) return;   /* the companion keys, not PTT */
    A->backlight_on();
    if (k == APP_KEY_EXIT) g.running = 0;
    else if (k == APP_KEY_3) setSound(g.spk ^ 1u);
}

__attribute__((section(".text.entry"), used)) void app_main(const app_api_t *api)
{
    uint32_t buf[BUF / 4u];                /* stack: the overlay has no room for it */
    const app_api_t *const A = api;
    g.A = A;
    g.buf = (uint8_t *)buf;
    g.prevKey = A->get_key();
    A->cfg_load(&g.spk, 1);
    if (g.spk > 3u) g.spk = 0;             /* never saved */
    A->backlight_on();
    A->radio_ctl(APP_RADIO_MODULATION, 0, NULL);            /* FM */
    g.bw = 0xFFu;
    sound();
    {   /* what a tone change costs on this radio: the companion sizes the lines by it */
        const uint16_t v = A->bk_read(0x71u);
        const uint32_t t = now();
        for (unsigned i = 0; i < 4u; i++) A->bk_write(0x71u, v);
        g.wrUs = (uint16_t)((now() - t) / 192u);
    }
    g.running = 1;
    g.redraw = 1;
    unsigned page = 9;
    while (g.running) {
        serialPump();
        streamPump();
        if (g.begin) { doTx(); page = 9; continue; }
        const uint32_t t = ms();
        if (g.host && t - g.heard > 3000u) {                /* the companion went away */
            g.host = 0;
            streamStop();
            g.info[0] = 0; g.pct = 0;
            g.redraw = 1;
        }
        if (t - g.tKey >= 30u) { g.tKey = t; keys(); A->backlight_update(); }
        if (g.host && t - g.tStatus >= 250u) { g.tStatus = t; status(); }
        if (t - g.tDraw >= 5000u) g.redraw = 1;
        if (page < 8u) A->blit_page((uint8_t)page++);        /* one page (1.5 ms) a turn */
        else if (g.redraw) { g.redraw = 0; g.tDraw = t; draw(); page = 0; }
    }
    streamStop();
    A->set_af(APP_AF_MUTE);
    A->audio_path(false);
}

uint64_t __aeabi_uidivmod(uint32_t n, uint32_t d) { return g.A->uidivmod(n, d); }
uint64_t __aeabi_uidiv(uint32_t n, uint32_t d) __attribute__((alias("__aeabi_uidivmod")));

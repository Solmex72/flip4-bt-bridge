/* pal_min.h - minimal Qualcomm PAL client ABI for armeabi-v7a.
 *
 * Transcribed from LineageOS android_vendor_qcom_opensource_arpal-lx,
 * branch lineage-21.0-caf-sm8450 (Android 14 base = this device's SDK 34):
 * PalDefs.h / PalApi.h. Only the subset pal-voicetest / flip4-audio need.
 *
 * The compiler lays these out with the same AAPCS rules libpalclient.so was
 * built with, so matching field order + types is enough - no manual offsets.
 * enum fields are 4-byte int; int64_t is 8-aligned on arm32 (AAPCS).
 */
#ifndef PAL_MIN_H
#define PAL_MIN_H

#include <stdint.h>
#include <stdbool.h>
#include <stddef.h>
#include <time.h>
#include <sys/types.h>

#define PAL_MAX_CHANNELS    64
#define PAL_MAX_CUSTOM_KEY  256

typedef uint64_t pal_stream_handle_t;

typedef enum {
    PAL_STREAM_VOICE_CALL_MUSIC  = 7,   /* inject audio into call uplink */
    PAL_STREAM_VOICE_CALL_RECORD = 11,  /* capture the call (incall record) */
    PAL_STREAM_PROXY             = 20,
} pal_stream_type_t;

typedef enum {
    PAL_AUDIO_OUTPUT       = 0x1,
    PAL_AUDIO_INPUT        = 0x2,
    PAL_AUDIO_INPUT_OUTPUT = 0x3,
} pal_stream_direction_t;

typedef enum {
    PAL_DEVICE_OUT_PROXY       = 16,
    PAL_DEVICE_IN_PROXY        = 34,
    PAL_DEVICE_IN_TELEPHONY_RX = 39,
} pal_device_id_t;

typedef enum {
    PAL_AUDIO_FMT_PCM_S16_LE = 0x1,  /* == PAL_AUDIO_FMT_DEFAULT_PCM */
} pal_audio_fmt_t;

typedef enum {
    INCALL_RECORD_VOICE_UPLINK          = 1,
    INCALL_RECORD_VOICE_DOWNLINK        = 2,  /* far-end only */
    INCALL_RECORD_VOICE_UPLINK_DOWNLINK = 3,  /* both legs mixed */
} pal_incall_record_direction;

typedef enum { PAL_STREAM_FLAG_NONE = 0 } pal_stream_flags_t;

struct pal_channel_info {
    uint16_t channels;
    uint8_t  ch_map[PAL_MAX_CHANNELS];
};

struct pal_media_config {
    uint32_t                sample_rate;
    uint32_t                bit_width;
    pal_audio_fmt_t         aud_fmt_id;
    struct pal_channel_info ch_info;
};

struct pal_usb_device_address {
    int card_id;
    int device_num;
};

typedef struct pal_device_custom_config {
    char custom_key[PAL_MAX_CUSTOM_KEY];
} pal_device_custom_config_t;

struct pal_device {
    pal_device_id_t               id;
    struct pal_media_config       config;
    struct pal_usb_device_address address;
    pal_device_custom_config_t    custom_config;
};

struct pal_stream_info {
    int64_t version;
    int64_t size;
    int64_t duration_us;
    bool    has_video;
    bool    is_streaming;
    int32_t loopback_type;
    int32_t tx_proxy_type;
    /* DEVICE ABI: this build's libpalclient lays the info union out at 48 bytes,
     * 8 more than the public lineage-21 header (newer PAL with extra field(s)
     * after tx_proxy_type). Measured live: without this, sample_rate landed in
     * flags and channels read 0 (getDeviceConfig EINVAL -22). This pad restores
     * the 48-byte union so flags/direction/media_config land at the right
     * offsets. ponytail: version knob the public header can't show. */
    int64_t _device_reserved;
};

struct pal_voice_record_info {
    int64_t                     version;
    int64_t                     size;
    pal_incall_record_direction record_direction;
};

struct pal_voice_call_info {
    uint32_t VSID;
    uint32_t tty_mode;
};

typedef union {
    struct pal_stream_info       opt_stream_info;
    struct pal_voice_record_info voice_rec_info;
    struct pal_voice_call_info   voice_call_info;
} pal_stream_info_t;

struct pal_stream_attributes {
    pal_stream_type_t       type;
    pal_stream_info_t       info;
    pal_stream_flags_t      flags;
    pal_stream_direction_t  direction;
    struct pal_media_config in_media_config;
    struct pal_media_config out_media_config;
    bool                    isComboHeadsetActive;
};

struct pal_extern_alloc_buff_info {
    int      alloc_handle;
    uint32_t alloc_size;
    uint32_t offset;
};

struct pal_buffer {
    uint8_t                          *buffer;
    size_t                            size;
    size_t                            offset;
    struct timespec                  *ts;
    uint32_t                          flags;
    size_t                            metadata_size;
    uint8_t                          *metadata;
    struct pal_extern_alloc_buff_info alloc_info;
    /* DEVICE ABI: this build's pal_buffer is larger than the public 40-byte
     * lineage-21 struct. Disassembly of pal_stream_write shows it reads fields
     * through offset 0x2c and copies them into the command handed to the
     * service's Stream::write; the public layout ends at 0x28, so those two
     * trailing words were uninitialized stack -> garbage metadata/alloc values
     * -> Stream::write SIGABRT. buffer(0x00) and size(0x04) match the device
     * (that's why pal_stream_read works), only the tail grew. Pad so the whole
     * touched region is inside the struct and stays memset-zeroed (= inline
     * buffer, no metadata, no extern alloc). ponytail: ABI margin the public
     * header can't show, same fix as pal_stream_info's _device_reserved. */
    uint8_t                           _device_tail[16];
};

/* pal_stream_set_buffer_size config. 3 x 4-byte on arm32 - verified against the
 * lib: pal_stream_set_buffer_size reads each cfg at offsets 0, 4, 8. */
struct pal_buffer_config {
    size_t buf_count;
    size_t buf_size;
    size_t max_metadata_size;
};

typedef int32_t (*pal_stream_callback)(pal_stream_handle_t *stream_handle,
        uint32_t event_id, uint32_t *event_data, uint32_t event_data_size,
        uint64_t cookie);

/* dlsym function-pointer types (libpalclient.so, C linkage). modifiers arg
 * is struct modifier_kv* in the header; we always pass NULL, so void*. */
typedef int32_t (*fn_pal_init)(void);
typedef void    (*fn_pal_deinit)(void);
typedef int32_t (*fn_pal_stream_open)(struct pal_stream_attributes *, uint32_t,
        struct pal_device *, uint32_t, void *, pal_stream_callback, uint64_t,
        pal_stream_handle_t **);
typedef int32_t (*fn_pal_stream_close)(pal_stream_handle_t *);
typedef int32_t (*fn_pal_stream_start)(pal_stream_handle_t *);
typedef int32_t (*fn_pal_stream_stop)(pal_stream_handle_t *);
typedef ssize_t (*fn_pal_stream_read)(pal_stream_handle_t *, struct pal_buffer *);
typedef ssize_t (*fn_pal_stream_write)(pal_stream_handle_t *, struct pal_buffer *);
typedef int32_t (*fn_pal_stream_set_buffer_size)(pal_stream_handle_t *,
        struct pal_buffer_config *in, struct pal_buffer_config *out);

#endif /* PAL_MIN_H */

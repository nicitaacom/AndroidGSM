/*
 * set_mixer_ctl — read/write ALSA mixer controls directly through control ioctls.
 *
 * Usage: set_mixer_ctl <card> --get <control_name...>
 *        set_mixer_ctl <card> --set <elem_idx> <value...> -- <control_name...>
 *        set_mixer_ctl <card> <control_name> <elem_idx> <value> [<value> ...] (legacy)
 *   e.g. set_mixer_ctl 0 --set 1 1 -- Incall_Music Audio Mixer MultiMedia1
 * More values fill elem_idx, elem_idx + 1, ... in ONE ioctl: "Voice Rx Gain" takes { step, session id, ramp ms } at
 * once - it has no read handler, so 3 calls of 1 value each would send 2 zeros along every time.
 *   e.g. set_mixer_ctl 0 "Voice Rx Gain" 0 3 -1 100
 */

#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <fcntl.h>
#include <unistd.h>
#include <errno.h>
#include <sys/ioctl.h>
#include <sound/asound.h>

static int find_numid(int fd, const char *name,
                      unsigned int *out_numid, unsigned int *out_count)
{
    struct snd_ctl_elem_list list;

    memset(&list, 0, sizeof(list));
    if (ioctl(fd, SNDRV_CTL_IOCTL_ELEM_LIST, &list) < 0) {
        perror("ELEM_LIST count"); return -1;
    }
    unsigned int total = list.count;
    if (!total) { fprintf(stderr, "no controls\n"); return -1; }

    struct snd_ctl_elem_id *ids = calloc(total, sizeof(*ids));
    if (!ids) { perror("calloc"); return -1; }

    memset(&list, 0, sizeof(list));
    list.space = total;
    list.pids  = ids;
    if (ioctl(fd, SNDRV_CTL_IOCTL_ELEM_LIST, &list) < 0) {
        perror("ELEM_LIST fill"); free(ids); return -1;
    }

    for (unsigned int i = 0; i < list.used; i++) {
        if (strcmp((char *)ids[i].name, name) == 0) {
            *out_numid = ids[i].numid;
            struct snd_ctl_elem_info info;
            memset(&info, 0, sizeof(info));
            info.id = ids[i];
            *out_count = (ioctl(fd, SNDRV_CTL_IOCTL_ELEM_INFO, &info) == 0)
                         ? info.count : 0;
            free(ids); return 0;
        }
    }
    fprintf(stderr, "control '%s' not found\n", name);
    free(ids); return -1;
}

static int join_words(char *dst, size_t dst_size, char *argv[], int first, int end)
{
    size_t used = 0;
    if (dst_size == 0 || first >= end) return -1;
    dst[0] = '\0';
    for (int i = first; i < end; i++) {
        size_t part_len = strlen(argv[i]);
        size_t separator_len = used ? 1 : 0;
        if (used + separator_len + part_len >= dst_size) return -1;
        if (separator_len) dst[used++] = ' ';
        memcpy(dst + used, argv[i], part_len);
        used += part_len;
        dst[used] = '\0';
    }
    return 0;
}

int main(int argc, char *argv[])
{
    int get_prefix = argc >= 4 && strcmp(argv[2], "--get") == 0;
    int get_suffix = argc >= 4 && strcmp(argv[argc - 1], "--get") == 0;
    int get_only = get_prefix || get_suffix;
    int explicit_set = argc >= 7 && strcmp(argv[2], "--set") == 0;
    int separator = -1;
    int valueStart = 4;
    unsigned int idx = 0;
    unsigned int valueCount = 0;
    char name_buffer[256];
    const char *name = NULL;

    if (get_prefix) {
        if (join_words(name_buffer, sizeof(name_buffer), argv, 3, argc) < 0) {
            fprintf(stderr, "missing or oversized control name\n");
            return 1;
        }
        name = name_buffer;
    } else if (get_suffix) {
        if (join_words(name_buffer, sizeof(name_buffer), argv, 2, argc - 1) < 0) {
            fprintf(stderr, "missing or oversized control name\n");
            return 1;
        }
        name = name_buffer;
    } else if (explicit_set) {
        for (int i = 4; i < argc; i++) {
            if (strcmp(argv[i], "--") == 0) { separator = i; break; }
        }
        if (separator <= 4 || join_words(name_buffer, sizeof(name_buffer), argv,
                                         separator + 1, argc) < 0) {
            fprintf(stderr, "Usage: %s <card> --set <elem_idx> <value...> -- <control_name...>\n", argv[0]);
            return 1;
        }
        name = name_buffer;
        idx = (unsigned int)atoi(argv[3]);
        valueCount = (unsigned int)(separator - 4);
    } else {
        if (argc < 5) {
            fprintf(stderr, "Usage: %s <card> --get <control_name...>\n"
                            "       %s <card> --set <elem_idx> <value...> -- <control_name...>\n"
                            "       %s <card> <control_name> <elem_idx> <value> [<value> ...]\n",
                    argv[0], argv[0], argv[0]);
            return 1;
        }
        name = argv[2];
        idx = (unsigned int)atoi(argv[3]);
        valueCount = (unsigned int)(argc - 4);
    }
    if (!get_only && valueCount == 0) {
        fprintf(stderr, "no values to write\n");
        return 1;
    }
    int card = atoi(argv[1]);

    char path[64];
    snprintf(path, sizeof(path), "/dev/snd/controlC%d", card);

    int fd = open(path, O_RDWR);
    if (fd < 0) { fprintf(stderr, "open %s: %s\n", path, strerror(errno)); return 1; }

    unsigned int numid = 0, count = 0;
    if (find_numid(fd, name, &numid, &count) < 0) { close(fd); return 1; }

    if (get_only) {
        struct snd_ctl_elem_value val;
        memset(&val, 0, sizeof(val));
        val.id.numid = numid;
        if (ioctl(fd, SNDRV_CTL_IOCTL_ELEM_READ, &val) < 0) {
            fprintf(stderr, "READ '%s': %s\n", name, strerror(errno));
            close(fd);
            return 1;
        }
        printf("VALUE: %ld (numid=%u count=%u)\n",
               val.value.integer.value[0], numid, count);
        close(fd);
        return 0;
    }

    if (!count) count = idx + valueCount;
    if (idx + valueCount > count) {
        fprintf(stderr, "elem_idx %u + %u values > count %u\n", idx, valueCount, count);
        close(fd); return 1;
    }

    struct snd_ctl_elem_value val;
    memset(&val, 0, sizeof(val));
    val.id.numid = numid;
    if (ioctl(fd, SNDRV_CTL_IOCTL_ELEM_READ, &val) < 0)
        fprintf(stderr, "warn: READ failed (%s), writing blind\n", strerror(errno));

    val.id.numid = numid;
    for (unsigned int i = 0; i < valueCount; i++) val.value.integer.value[idx + i] = atol(argv[valueStart + i]);

    if (ioctl(fd, SNDRV_CTL_IOCTL_ELEM_WRITE, &val) < 0) {
        fprintf(stderr, "WRITE '%s'[%u..]: %s\n", name, idx, strerror(errno));
        close(fd); return 1;
    }

    printf("OK: '%s'[%u..%u] =", name, idx, idx + valueCount - 1);
    for (unsigned int i = 0; i < valueCount; i++) printf(" %ld", val.value.integer.value[idx + i]);
    printf("  (numid=%u count=%u)\n", numid, count);
    close(fd); return 0;
}

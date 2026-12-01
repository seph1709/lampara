// zstd layers (newer images compress their layers with zstd, which busybox cannot read):
// decompressed with zstd's own decoder (third_party/zstd, BSD) into a plain tar.
#define _GNU_SOURCE
#include "engine.h"

#include <stdio.h>
#include <stdlib.h>

#define ZSTD_STATIC_LINKING_ONLY
#include "zstd.h"

int unzstd_file(const char *in_path, const char *out_path, char *err, size_t errn) {
    FILE *in = fopen(in_path, "rbe"), *out = fopen(out_path, "wbe");
    if (!in || !out) {
        if (in) fclose(in);
        if (out) fclose(out);
        snprintf(err, errn, "cannot open a layer to decompress");
        return -1;
    }
    ZSTD_DCtx *dctx = ZSTD_createDCtx();
    // Layers may use long-distance windows (up to 2^31): allow them, as zstd -d --long=31.
    ZSTD_DCtx_setParameter(dctx, ZSTD_d_windowLogMax, 31);
    size_t in_cap = ZSTD_DStreamInSize(), out_cap = ZSTD_DStreamOutSize();
    void *ib = malloc(in_cap), *ob = malloc(out_cap);
    int rc = 0;
    size_t n, last = 0;
    while ((n = fread(ib, 1, in_cap, in)) > 0) {
        ZSTD_inBuffer input = {ib, n, 0};
        while (input.pos < input.size) {
            ZSTD_outBuffer output = {ob, out_cap, 0};
            last = ZSTD_decompressStream(dctx, &output, &input);
            if (ZSTD_isError(last)) {
                snprintf(err, errn, "a zstd layer is damaged: %s", ZSTD_getErrorName(last));
                rc = -1;
                goto done;
            }
            if (fwrite(ob, 1, output.pos, out) != output.pos) {
                snprintf(err, errn, "cannot write a decompressed layer (disk full?)");
                rc = -1;
                goto done;
            }
        }
    }
    if (last != 0) {
        snprintf(err, errn, "a zstd layer ended early");
        rc = -1;
    }
done:
    ZSTD_freeDCtx(dctx);
    free(ib);
    free(ob);
    fclose(in);
    if (fclose(out) != 0 && rc == 0) {
        snprintf(err, errn, "cannot write a decompressed layer");
        rc = -1;
    }
    return rc;
}

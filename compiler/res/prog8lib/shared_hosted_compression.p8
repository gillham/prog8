; RLE decompression for the virtual and llvm targets, which have no 6502 assembly; encode_rle comes from shared_prog8_compression

%import shared_prog8_compression

compression {

    sub decode_rle(^^ubyte @zp compressed, ^^ubyte @zp target, uword maxsize) -> uword {
        ^^ubyte orig_target = target
        ^^ubyte limit = target+maxsize

        while target<limit {
            cx16.r2L = @(compressed)
            if cx16.r2L >= 128 {
                if cx16.r2L==128
                    break
                ; replicate the next byte -n+1 times
                compressed++
                cx16.r3L = @(compressed)
                repeat 2+(cx16.r2L^255) {
                    @(target) = cx16.r3L
                    target++
                }
                compressed++
            } else {
                ; copy the next n+1 bytes
                compressed++
                repeat cx16.r2L+1 {
                    @(target) = @(compressed)
                    compressed++
                    target++
                }
            }
        }
        return (target-orig_target) as uword
    }

}

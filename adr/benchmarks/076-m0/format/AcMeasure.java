import io.airlift.compress.v3.zstd.ZstdJavaCompressor;
import io.airlift.compress.v3.zstd.ZstdJavaDecompressor;
import io.airlift.compress.v3.zstd.ZstdNativeCompressor;
import java.nio.file.*;
import java.util.*;

/** Compressed size of each chunk directory with aircompressor-v3: pure-Java (fixed level) and native at 3 and 9. */
public class AcMeasure {
    public static void main(String[] args) throws Exception {
        Path root = Path.of(args[0]);
        long n = Long.parseLong(args[2]);
        List<Path> files = new ArrayList<>();
        try (var s = Files.list(root.resolve(args[1]))) { s.sorted().forEach(files::add); }
        long java = 0, nat3 = 0, nat9 = 0; long t0 = System.nanoTime(); long tj = 0;
        var jc = new ZstdJavaCompressor();
        var jd = new ZstdJavaDecompressor();
        for (Path f : files) {
            byte[] in = Files.readAllBytes(f);
            byte[] out = new byte[jc.maxCompressedLength(in.length)];
            long a = System.nanoTime();
            int len = jc.compress(in, 0, in.length, out, 0, out.length);
            tj += System.nanoTime() - a;
            java += len;
            byte[] back = new byte[in.length];
            int dl = jd.decompress(out, 0, len, back, 0, back.length);
            if (dl != in.length || !Arrays.equals(in, back)) throw new IllegalStateException("round trip " + f);
            if (ZstdNativeCompressor.isEnabled()) {
                for (int level : new int[]{3, 9}) {
                    var nc = new ZstdNativeCompressor(level);
                    byte[] o = new byte[(int) nc.maxCompressedLength(in.length)];
                    int l = nc.compress(in, 0, in.length, o, 0, o.length);
                    // the pure-Java decompressor reads native frames
                    byte[] b2 = new byte[in.length];
                    if (jd.decompress(o, 0, l, b2, 0, b2.length) != in.length || !Arrays.equals(in, b2))
                        throw new IllegalStateException("native round trip " + f);
                    if (level == 3) nat3 += l; else nat9 += l;
                }
            }
        }
        System.out.printf("%s: java(fixed L3) %.1f B/%s (%.1fs), native L3 %.1f, native L9 %.1f, native enabled=%s%n",
                args[1], java / (double) n, args[3], tj / 1e9, nat3 / (double) n, nat9 / (double) n,
                ZstdNativeCompressor.isEnabled());
    }
}

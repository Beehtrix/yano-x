import io.airlift.compress.v3.zstd.*;
public class JavaOnly {
    public static void main(String[] a) throws Exception {
        byte[] in = new byte[1 << 20];
        for (int i = 0; i < in.length; i++) in[i] = (byte) (i % 251);
        var c = new ZstdJavaCompressor();
        byte[] out = new byte[c.maxCompressedLength(in.length)];
        int n = c.compress(in, 0, in.length, out, 0, out.length);
        byte[] back = new byte[in.length];
        int m = new ZstdJavaDecompressor().decompress(out, 0, n, back, 0, back.length);
        System.out.println("ok " + n + " " + (m == in.length && java.util.Arrays.equals(in, back)));
        System.out.println(ProcessHandle.current().pid());
    }
}

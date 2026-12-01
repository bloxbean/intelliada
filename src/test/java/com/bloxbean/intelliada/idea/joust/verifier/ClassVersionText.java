package com.bloxbean.intelliada.idea.joust.verifier;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * Tests (M3B-FAB-47): a class file with every occurrence of one version string in its UTF-8 constants replaced by
 * another, re-serialized with the corrected lengths, so two builds that differ only in that string compare equal.
 */
final class ClassVersionText {

    private ClassVersionText() {
    }

    static byte[] normalized(byte[] cls, String from, String to) throws IOException {
        DataInputStream in = new DataInputStream(new java.io.ByteArrayInputStream(cls));
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(buf);
        out.writeInt(in.readInt());          // magic
        out.writeShort(in.readUnsignedShort());   // minor
        out.writeShort(in.readUnsignedShort());   // major
        int count = in.readUnsignedShort();
        out.writeShort(count);
        for (int i = 1; i < count; i++) {
            int tag = in.readUnsignedByte();
            out.writeByte(tag);
            switch (tag) {
                case 1 -> {   // Utf8 (modified UTF-8; the version strings are ASCII)
                    byte[] b = new byte[in.readUnsignedShort()];
                    in.readFully(b);
                    String s = new String(b, StandardCharsets.ISO_8859_1).replace(from, to);
                    byte[] n = s.getBytes(StandardCharsets.ISO_8859_1);
                    out.writeShort(n.length);
                    out.write(n);
                }
                case 3, 4, 9, 10, 11, 12, 17, 18 -> out.write(in.readNBytes(4));
                case 5, 6 -> {
                    out.write(in.readNBytes(8));
                    i++;
                }
                case 7, 8, 16, 19, 20 -> out.write(in.readNBytes(2));
                case 15 -> out.write(in.readNBytes(3));
                default -> throw new IOException("unknown constant tag " + tag);
            }
        }
        out.write(in.readAllBytes());
        return buf.toByteArray();
    }
}

package org.frknkrc44.hma_oss.zygote.hook;

/**
 * ABK RKP_VB_STATE_ABK: rewrite the RKP ProvisioningInfo extension return value.
 *
 * Duck Detector (and any app using the same JCA X.509 API) reads
 * {@code X509Certificate.getExtensionValue("1.3.6.1.4.1.11129.2.1.30")}, which is a
 * DER OCTET STRING wrapping a CBOR map. Key 8 of that map is the verified boot state
 * recorded when the RKP key was provisioned. On this device that historical value is
 * "orange" while the current boot state is verified/locked.
 *
 * We only rewrite that returned value; the certificate DER and therefore its Google
 * signature are untouched. The map header is length-count based, so replacing the
 * key-8 text item only needs the outer OCTET STRING length to be recomputed.
 *
 * Fail-open: any malformed input returns null and the caller keeps the original bytes.
 */
public final class RkpProvisioningExtension {
    private static final byte[] GREEN_TEXT_ITEM = {
            0x65, 'g', 'r', 'e', 'e', 'n'
    };
    private static final int MAX_DEPTH = 16;

    private RkpProvisioningExtension() {
    }

    /**
     * @param extension DER-encoded value returned by X509Certificate.getExtensionValue()
     * @return rewritten extension value, or null when no change is needed / possible
     */
    public static byte[] patch(byte[] extension) {
        if (extension == null) return null;

        int[] payload = readDerOctetString(extension);
        if (payload == null) return null;

        int payloadStart = payload[0];
        int payloadEnd = payload[1];
        int[] key8 = findKey8Value(extension, payloadStart, payloadEnd);
        if (key8 == null) return null;

        int valueStart = key8[0];
        int valueEnd = key8[1];
        CborHead head = readCborHead(extension, valueStart, payloadEnd);
        if (head == null || head.indefinite || head.major != 3) return null;

        // The key-8 value must be a definite-length text string; keep unusual encodings untouched.
        long valueLength = head.value;
        if (valueLength < 0 || valueLength > Integer.MAX_VALUE) return null;
        if (head.end + (int) valueLength != valueEnd) return null;

        if (isText(extension, head.end, "green")) return null;

        int payloadLength = payloadEnd - payloadStart;
        int oldValueLength = valueEnd - valueStart;
        byte[] newPayload = new byte[payloadLength - oldValueLength + GREEN_TEXT_ITEM.length];
        int before = valueStart - payloadStart;
        System.arraycopy(extension, payloadStart, newPayload, 0, before);
        System.arraycopy(GREEN_TEXT_ITEM, 0, newPayload, before, GREEN_TEXT_ITEM.length);
        System.arraycopy(
                extension,
                valueEnd,
                newPayload,
                before + GREEN_TEXT_ITEM.length,
                payloadEnd - valueEnd
        );
        return encodeDerOctetString(newPayload);
    }

    /** Returns {contentStart, contentEnd} for a DER OCTET STRING occupying the whole array. */
    private static int[] readDerOctetString(byte[] in) {
        if (in.length < 2 || (in[0] & 0xff) != 0x04) return null;
        long[] length = readDerLength(in, 1);
        if (length == null) return null;
        long end = length[1] + length[0];
        if (length[0] < 0 || end != in.length) return null;
        return new int[]{(int) length[1], (int) end};
    }

    private static byte[] encodeDerOctetString(byte[] payload) {
        int length = payload.length;
        int lengthBytes;
        if (length < 0x80) {
            lengthBytes = 1;
        } else if (length <= 0xff) {
            lengthBytes = 2;
        } else if (length <= 0xffff) {
            lengthBytes = 3;
        } else if (length <= 0xffffff) {
            lengthBytes = 4;
        } else {
            lengthBytes = 5;
        }
        byte[] out = new byte[1 + lengthBytes + length];
        out[0] = 0x04;
        int pos;
        if (length < 0x80) {
            out[1] = (byte) length;
            pos = 2;
        } else {
            out[1] = (byte) (0x80 | (lengthBytes - 1));
            for (int i = lengthBytes - 1; i >= 1; i--) {
                out[1 + i] = (byte) (length >>> (8 * (lengthBytes - 1 - i)));
            }
            pos = 1 + lengthBytes;
        }
        System.arraycopy(payload, 0, out, pos, length);
        return out;
    }

    /** @return {length, contentStart} */
    private static long[] readDerLength(byte[] in, int pos) {
        if (pos >= in.length) return null;
        int first = in[pos] & 0xff;
        if (first < 0x80) return new long[]{first, pos + 1L};
        int count = first & 0x7f;
        if (count == 0 || count > 4 || pos + 1 + count > in.length) return null;
        long length = 0;
        for (int i = 0; i < count; i++) {
            length = (length << 8) | (in[pos + 1 + i] & 0xff);
        }
        return new long[]{length, pos + 1L + count};
    }

    /**
     * Locate the value range of top-level CBOR map key 8.
     * Returns {valueStart, valueEnd} relative to the whole extension array.
     */
    private static int[] findKey8Value(byte[] in, int start, int end) {
        CborHead map = readCborHead(in, start, end);
        if (map == null || map.major != 5) return null;

        int pos = map.end;
        long count = map.value;
        boolean indefinite = map.indefinite;
        if (!indefinite) {
            if (count < 0) return null;
            long remaining = end - pos;
            if (count > remaining) return null;
        }

        int foundStart = -1;
        int foundEnd = -1;
        long index = 0;
        while (indefinite
                ? pos < end && (in[pos] & 0xff) != 0xff
                : index < count) {
            if (pos >= end) return null;

            CborHead key = readCborHead(in, pos, end);
            if (key == null) return null;
            boolean isKey8 = !key.indefinite && key.major == 0 && key.value == 8;

            int keyEnd = skipCborItem(in, pos, end, 0);
            if (keyEnd < 0) return null;
            int valueStart = keyEnd;
            int valueEnd = skipCborItem(in, valueStart, end, 0);
            if (valueEnd < 0) return null;

            if (isKey8) {
                if (foundStart >= 0) return null; // duplicate keys are not expected
                foundStart = valueStart;
                foundEnd = valueEnd;
            }

            pos = valueEnd;
            index++;
            if (!indefinite && index > count) return null;
        }

        if (indefinite) {
            if (pos >= end || (in[pos] & 0xff) != 0xff) return null;
            pos++;
        }
        if (pos != end) return null; // trailing bytes would make the CBOR decoder reject it
        if (foundStart < 0) return null;
        return new int[]{foundStart, foundEnd};
    }

    /** Validate and skip one CBOR item, returning the position after it. */
    private static int skipCborItem(byte[] in, int pos, int end, int depth) {
        if (depth > MAX_DEPTH) return -1;
        CborHead head = readCborHead(in, pos, end);
        if (head == null) return -1;

        if (head.indefinite) {
            if (head.major == 2 || head.major == 3) {
                int p = head.end;
                while (true) {
                    if (p >= end) return -1;
                    if ((in[p] & 0xff) == 0xff) return p + 1;
                    p = skipCborItem(in, p, end, depth + 1);
                    if (p < 0) return -1;
                }
            }
            if (head.major == 4 || head.major == 5) {
                int p = head.end;
                while (true) {
                    if (p >= end) return -1;
                    if ((in[p] & 0xff) == 0xff) return p + 1;
                    p = skipCborItem(in, p, end, depth + 1);
                    if (p < 0) return -1;
                    if (head.major == 5) {
                        p = skipCborItem(in, p, end, depth + 1);
                        if (p < 0) return -1;
                    }
                }
            }
            return -1; // indefinite-length integers/tags are invalid
        }

        int p = head.end;
        switch (head.major) {
            case 0:
            case 1:
            case 7:
                return p;
            case 2:
            case 3: {
                long finish = p + head.value;
                if (head.value < 0 || finish > end) return -1;
                return (int) finish;
            }
            case 4: {
                if (head.value < 0 || head.value > end - p) return -1;
                for (long i = 0; i < head.value; i++) {
                    p = skipCborItem(in, p, end, depth + 1);
                    if (p < 0) return -1;
                }
                return p;
            }
            case 5: {
                if (head.value < 0 || head.value > end - p) return -1;
                for (long i = 0; i < head.value; i++) {
                    p = skipCborItem(in, p, end, depth + 1);
                    if (p < 0) return -1;
                    p = skipCborItem(in, p, end, depth + 1);
                    if (p < 0) return -1;
                }
                return p;
            }
            case 6:
                return skipCborItem(in, p, end, depth + 1);
            default:
                return -1;
        }
    }

    private static CborHead readCborHead(byte[] in, int pos, int end) {
        if (pos >= end) return null;
        int first = in[pos] & 0xff;
        int major = first >>> 5;
        int additional = first & 0x1f;
        int p = pos + 1;

        if (additional < 24) {
            return new CborHead(major, additional, p, false);
        }
        switch (additional) {
            case 24:
                if (p + 1 > end) return null;
                return new CborHead(major, in[p] & 0xffL, p + 1, false);
            case 25:
                if (p + 2 > end) return null;
                return new CborHead(major, readUnsigned(in, p, 2), p + 2, false);
            case 26:
                if (p + 4 > end) return null;
                return new CborHead(major, readUnsigned(in, p, 4), p + 4, false);
            case 27:
                if (p + 8 > end) return null;
                return new CborHead(major, readUnsigned(in, p, 8), p + 8, false);
            case 31:
                return new CborHead(major, -1, p, true);
            default:
                return null;
        }
    }

    private static long readUnsigned(byte[] in, int pos, int count) {
        long value = 0;
        for (int i = 0; i < count; i++) {
            value = (value << 8) | (in[pos + i] & 0xffL);
        }
        return value;
    }

    private static boolean isText(byte[] in, int start, String expected) {
        if (expected.length() > in.length - start) return false;
        for (int i = 0; i < expected.length(); i++) {
            if ((in[start + i] & 0xff) != expected.charAt(i)) return false;
        }
        return true;
    }

    private static final class CborHead {
        final int major;
        final long value;
        final int end;
        final boolean indefinite;

        CborHead(int major, long value, int end, boolean indefinite) {
            this.major = major;
            this.value = value;
            this.end = end;
            this.indefinite = indefinite;
        }
    }
}

package org.frknkrc44.hma_oss.zygote.hook;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;

/**
 * ABK RKP_VB_STATE_ABK: keep the raw certificate bytes consistent with the
 * ProvisioningInfo extension value returned by getExtensionValue().
 *
 * The first version of this hook only rewrote the return value of
 * X509Certificate#getExtensionValue("1.3.6.1.4.1.11129.2.1.30").  A newer detector
 * compares that value with the extension bytes parsed from X509Certificate#getEncoded()
 * (or getTBSCertificate()) and reports "extensionTampered".  This class rewrites the
 * ProvisioningInfo extnValue inside a DER certificate/TBSCertificate so both system
 * APIs return the same green state.
 *
 * Only the extnValue OCTET STRING of the ProvisioningInfo extension is changed; every
 * enclosing DER length is recomputed.  The signatureValue is copied unchanged.  Any
 * caller that re-parses the returned bytes and verifies the chain will see BAD_SIGNATURE
 * for this certificate; RkpProvisioningInfoHook suppresses exactly that expected failure
 * for certificates carrying the ProvisioningInfo extension.  The same hook also rewrites
 * the Keystore2 binder metadata chain blob with this class so raw binder chains and
 * X509Certificate#getEncoded() stay byte-identical across system APIs.
 *
 * Fail-open: returns null when the input is malformed or has no ProvisioningInfo
 * extension, so the caller keeps the original value.
 */
public final class RkpCertificateDer {
    private static final byte[] PROVISIONING_INFO_OID = {
            0x2b, 0x06, 0x01, 0x04, 0x01, (byte) 0xd6, 0x79, 0x02, 0x01, 0x1e
    };

    private RkpCertificateDer() {
    }

    /** Patch a DER Certificate SEQUENCE, or return null when no change is needed. */
    public static byte[] patchCertificate(byte[] der) {
        if (der == null) return null;
        try {
            Tlv outer = read(der, 0, der.length);
            if (outer == null || outer.tag != 0x30 || outer.next != der.length) return null;

            Tlv tbs = read(der, outer.contentStart, outer.contentEnd);
            if (tbs == null || tbs.tag != 0x30 || tbs.next > outer.contentEnd) return null;

            byte[] patchedTbs = patchTbs(der, tbs);
            if (patchedTbs == null) return null;

            int remaining = outer.contentEnd - tbs.next;
            byte[] content = new byte[patchedTbs.length + remaining];
            System.arraycopy(patchedTbs, 0, content, 0, patchedTbs.length);
            System.arraycopy(der, tbs.next, content, patchedTbs.length, remaining);
            return encode(0x30, content);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Patch a concatenated DER certificate chain (the byte[] stored in KeyMetadata.certificate
     * or KeyMetadata.certificateChain), or return null when no certificate changes.
     * Every top-level SEQUENCE must be a complete certificate; otherwise fail open.
     */
    public static byte[] patchCertificateChain(byte[] chain) {
        if (chain == null || chain.length == 0) return null;
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream(chain.length);
            int pos = 0;
            boolean changed = false;
            while (pos < chain.length) {
                Tlv cert = read(chain, pos, chain.length);
                if (cert == null || cert.tag != 0x30) return null;
                byte[] original = Arrays.copyOfRange(chain, pos, cert.next);
                byte[] patched = patchCertificate(original);
                if (patched != null) {
                    out.write(patched, 0, patched.length);
                    changed = true;
                } else {
                    out.write(original, 0, original.length);
                }
                pos = cert.next;
            }
            if (pos != chain.length || !changed) return null;
            return out.toByteArray();
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Patch a DER TBSCertificate SEQUENCE, or return null when no change is needed. */
    public static byte[] patchTbsCertificate(byte[] tbsDer) {
        if (tbsDer == null) return null;
        try {
            Tlv tbs = read(tbsDer, 0, tbsDer.length);
            if (tbs == null || tbs.tag != 0x30 || tbs.next != tbsDer.length) return null;
            return patchTbs(tbsDer, tbs);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static byte[] patchTbs(byte[] in, Tlv tbs) {
        int a3Start = -1;
        int a3End = -1;
        int pos = tbs.contentStart;
        while (pos < tbs.contentEnd) {
            Tlv child = read(in, pos, tbs.contentEnd);
            if (child == null) return null;
            if (child.tag == 0xa3) {
                if (a3Start >= 0) return null;
                a3Start = child.start;
                a3End = child.next;
            }
            pos = child.next;
        }
        if (pos != tbs.contentEnd || a3Start < 0) return null;

        Tlv a3 = read(in, a3Start, a3End);
        if (a3 == null || a3.tag != 0xa3) return null;
        Tlv extensions = read(in, a3.contentStart, a3.contentEnd);
        if (extensions == null || extensions.tag != 0x30 || extensions.next != a3.contentEnd) {
            return null;
        }

        int extPos = extensions.contentStart;
        boolean changed = false;
        ByteArrayOutputStream extOut =
                new ByteArrayOutputStream(extensions.contentEnd - extensions.contentStart);
        while (extPos < extensions.contentEnd) {
            Tlv extension = read(in, extPos, extensions.contentEnd);
            if (extension == null || extension.tag != 0x30) return null;

            byte[] patchedExtension = patchExtension(in, extension);
            if (patchedExtension != null) {
                extOut.write(patchedExtension, 0, patchedExtension.length);
                changed = true;
            } else {
                extOut.write(in, extension.start, extension.next - extension.start);
            }
            extPos = extension.next;
        }
        if (extPos != extensions.contentEnd || !changed) return null;

        byte[] extensionsTlv = encode(0x30, extOut.toByteArray());
        byte[] a3Tlv = encode(0xa3, extensionsTlv);

        ByteArrayOutputStream tbsOut = new ByteArrayOutputStream();
        tbsOut.write(in, tbs.contentStart, a3Start - tbs.contentStart);
        tbsOut.write(a3Tlv, 0, a3Tlv.length);
        tbsOut.write(in, a3End, tbs.contentEnd - a3End);
        return encode(0x30, tbsOut.toByteArray());
    }

    private static byte[] patchExtension(byte[] in, Tlv extension) {
        int pos = extension.contentStart;
        Tlv oid = read(in, pos, extension.contentEnd);
        if (oid == null || oid.tag != 0x06) return null;

        boolean match = oid.contentEnd - oid.contentStart == PROVISIONING_INFO_OID.length;
        if (match) {
            for (int i = 0; i < PROVISIONING_INFO_OID.length; i++) {
                if (in[oid.contentStart + i] != PROVISIONING_INFO_OID[i]) {
                    match = false;
                    break;
                }
            }
        }
        if (!match) return null;

        pos = oid.next;
        Tlv critical = null;
        Tlv extnValue = null;
        while (pos < extension.contentEnd) {
            Tlv tlv = read(in, pos, extension.contentEnd);
            if (tlv == null) return null;
            if (tlv.tag == 0x01) {
                if (critical != null) return null;
                critical = tlv;
            } else if (tlv.tag == 0x04) {
                if (extnValue != null) return null;
                extnValue = tlv;
            } else {
                return null;
            }
            pos = tlv.next;
        }
        if (pos != extension.contentEnd || extnValue == null) return null;

        byte[] originalValue = Arrays.copyOfRange(in, extnValue.start, extnValue.next);
        byte[] patchedValue = RkpProvisioningExtension.patch(originalValue);
        if (patchedValue == null) return null;

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(in, oid.start, oid.next - oid.start);
        if (critical != null) {
            out.write(in, critical.start, critical.next - critical.start);
        }
        out.write(patchedValue, 0, patchedValue.length);
        return encode(0x30, out.toByteArray());
    }

    /** Read one definite-length DER TLV whose tag fits in one byte. */
    private static Tlv read(byte[] in, int pos, int end) {
        if (in == null || pos < 0 || pos >= end || pos >= in.length) return null;

        int start = pos;
        int tag = in[pos++] & 0xff;
        if ((tag & 0x1f) == 0x1f) return null;
        if (pos >= end) return null;

        int firstLength = in[pos++] & 0xff;
        long length;
        if (firstLength < 0x80) {
            length = firstLength;
        } else {
            int count = firstLength & 0x7f;
            if (count == 0 || count > 4 || pos + count > end) return null;
            length = 0;
            for (int i = 0; i < count; i++) {
                length = (length << 8) | (in[pos++] & 0xffL);
            }
        }
        if (length < 0 || length > Integer.MAX_VALUE) return null;
        int contentStart = pos;
        long contentEnd = (long) contentStart + length;
        if (contentEnd > end) return null;
        int endPos = (int) contentEnd;
        return new Tlv(tag, start, contentStart, endPos, endPos);
    }

    private static byte[] encode(int tag, byte[] content) {
        byte[] length = encodeLength(content.length);
        byte[] out = new byte[1 + length.length + content.length];
        out[0] = (byte) tag;
        System.arraycopy(length, 0, out, 1, length.length);
        System.arraycopy(content, 0, out, 1 + length.length, content.length);
        return out;
    }

    private static byte[] encodeLength(int length) {
        if (length < 0x80) {
            return new byte[]{(byte) length};
        }
        int bytes = 0;
        int value = length;
        while (value > 0) {
            bytes++;
            value >>>= 8;
        }
        byte[] out = new byte[1 + bytes];
        out[0] = (byte) (0x80 | bytes);
        for (int i = bytes; i >= 1; i--) {
            out[i] = (byte) (length >>> (8 * (bytes - i)));
        }
        return out;
    }

    private static final class Tlv {
        final int tag;
        final int start;
        final int contentStart;
        final int contentEnd;
        final int next;

        Tlv(int tag, int start, int contentStart, int contentEnd, int next) {
            this.tag = tag;
            this.start = start;
            this.contentStart = contentStart;
            this.contentEnd = contentEnd;
            this.next = next;
        }
    }
}

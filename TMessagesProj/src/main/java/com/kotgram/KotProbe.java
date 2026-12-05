package com.kotgram;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

// Our own proxy check, no telegram internals involved.
//
// telegram's checkProxy can't help us when it matters most: it needs a session with the
// datacenter first, and on a fresh install there is none until some proxy already works.
// it also runs only 4 checks at a time. so here we do the honest thing ourselves: connect,
// do the same obfuscated (or fake-tls) handshake the app does, ask telegram's dc for req_pq
// and wait for its answer. if resPQ comes back, the proxy really carries telegram traffic.
//
// plain java on purpose, no android classes, so it can be tested on a pc against real lists.
public final class KotProbe {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int DC = 2;

    private KotProbe() {
    }

    // ms from connect to telegram's answer, or -1
    public static long probe(String host, int port, String secretText, int timeoutMs) {
        byte[] secret = decodeSecret(secretText);
        if (secret == null) return -1;
        byte[] key;
        String domain = null;
        int tag;
        if (secret.length >= 17 && (secret[0] & 0xff) == 0xee) {
            key = Arrays.copyOfRange(secret, 1, 17);
            domain = new String(secret, 17, secret.length - 17);
            tag = 0xdd;
        } else if (secret.length >= 17 && (secret[0] & 0xff) == 0xdd) {
            key = Arrays.copyOfRange(secret, 1, 17);
            tag = 0xdd;
        } else if (secret.length == 16) {
            key = secret;
            tag = 0xee;
        } else {
            return -1;
        }

        long start = System.nanoTime();
        try (Socket socket = new Socket()) {
            socket.setTcpNoDelay(true);
            socket.connect(new InetSocketAddress(host, port), timeoutMs);
            socket.setSoTimeout(Math.max(500, timeoutMs - elapsed(start)));
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();
            boolean tls = domain != null;

            if (tls) {
                byte[] hello = TlsHello.build(domain);
                byte[] digest = hmac(key, hello);
                int now = (int) (System.currentTimeMillis() / 1000L);
                int old = le32(digest, 28);
                putLe32(digest, 28, old ^ now);
                System.arraycopy(digest, 0, hello, 11, 32);
                out.write(hello);
                out.flush();
                if (!readServerHello(in, key, digest)) return -1;
            }

            return mtproto(in, out, key, tag, tls) ? Math.max(1, elapsed(start)) : -1;
        } catch (Exception e) {
            return -1;
        }
    }

    // obfuscated transport + req_pq_multi -> resPQ. key == null means no secret (socks)
    private static boolean mtproto(InputStream in, OutputStream out, byte[] key, int tag, boolean tls) throws Exception {
        // obfuscated2 header, the same rules as tgnet's Connection.cpp
        byte[] init = new byte[64];
        while (true) {
            RANDOM.nextBytes(init);
            int v = le32(init, 0), v2 = le32(init, 4);
            if (tls) break;
            if ((init[0] & 0xff) != 0xef && v != 0x44414548 && v != 0x54534f50 && v != 0x20544547
                    && v != 0x4954504f && v != 0xeeeeeeee && v != 0xdddddddd && v != 0x02010316 && v2 != 0) {
                break;
            }
        }
        init[56] = init[57] = init[58] = init[59] = (byte) tag;
        if (key != null) {
            // only the proxy reads the dc number, a direct (socks) connection already picked it
            init[60] = (byte) (DC & 0xff);
            init[61] = (byte) ((DC >> 8) & 0xff);
        }

        byte[] fwd = Arrays.copyOfRange(init, 8, 56);
        byte[] rev = new byte[48];
        for (int i = 0; i < 48; i++) rev[i] = init[55 - i];
        Cipher enc = ctr(key == null ? Arrays.copyOfRange(fwd, 0, 32) : sha256(Arrays.copyOfRange(fwd, 0, 32), key), Arrays.copyOfRange(fwd, 32, 48));
        Cipher dec = ctr(key == null ? Arrays.copyOfRange(rev, 0, 32) : sha256(Arrays.copyOfRange(rev, 0, 32), key), Arrays.copyOfRange(rev, 32, 48));
        byte[] encInit = enc.update(init);
        System.arraycopy(encInit, 56, init, 56, 8);

        // req_pq_multi, unencrypted message
        byte[] nonce = new byte[16];
        RANDOM.nextBytes(nonce);
        byte[] msg = new byte[40];
        long ms = System.currentTimeMillis();
        long msgId = ((ms / 1000L) << 32) | (((ms % 1000L) << 22) & 0xfffffffcL);
        putLe64(msg, 8, msgId);
        putLe32(msg, 16, 20);
        putLe32(msg, 20, 0xbe7e8ef1);
        System.arraycopy(nonce, 0, msg, 24, 16);

        int pad = tag == 0xdd ? RANDOM.nextInt(16) : 0;
        byte[] packet = new byte[4 + msg.length + pad];
        putLe32(packet, 0, msg.length + pad);
        System.arraycopy(msg, 0, packet, 4, msg.length);
        if (pad > 0) {
            byte[] p = new byte[pad];
            RANDOM.nextBytes(p);
            System.arraycopy(p, 0, packet, 4 + msg.length, pad);
        }
        byte[] body = concat(init, enc.update(packet));

        if (tls) {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            b.write(new byte[]{0x14, 0x03, 0x03, 0x00, 0x01, 0x01, 0x17, 0x03, 0x03});
            b.write((body.length >> 8) & 0xff);
            b.write(body.length & 0xff);
            b.write(body);
            out.write(b.toByteArray());
        } else {
            out.write(body);
        }
        out.flush();

        Reader r = new Reader(in, tls, dec);
        int len = le32(r.read(4), 0);
        if (len < 40 || len > 1024) return false; // a short packet is an error code from the dc
        byte[] resp = r.read(40);
        if (le32(resp, 20) != 0x05162463) return false;
        if (!Arrays.equals(Arrays.copyOfRange(resp, 24, 40), nonce)) return false;
        return true;
    }

    // socks5: the proxy opens a plain tcp connection to the dc, then it's the usual obfuscated
    // transport without a secret, exactly what telegram does over socks
    public static long probeSocks(String host, int port, String user, String pass, int timeoutMs) {
        long start = System.nanoTime();
        try (Socket socket = new Socket()) {
            socket.setTcpNoDelay(true);
            socket.connect(new InetSocketAddress(host, port), timeoutMs);
            socket.setSoTimeout(Math.max(500, timeoutMs - elapsed(start)));
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();
            boolean auth = user != null && !user.isEmpty();
            out.write(auth ? new byte[]{5, 2, 0, 2} : new byte[]{5, 1, 0});
            out.flush();
            byte[] m = readFully(in, 2);
            if (m[0] != 5) return -1;
            if (m[1] == 2) {
                if (!auth) return -1;
                byte[] u = user.getBytes("UTF-8"), p = (pass == null ? "" : pass).getBytes("UTF-8");
                ByteArrayOutputStream b = new ByteArrayOutputStream();
                b.write(1);
                b.write(u.length);
                b.write(u);
                b.write(p.length);
                b.write(p);
                out.write(b.toByteArray());
                out.flush();
                if (readFully(in, 2)[1] != 0) return -1;
            } else if (m[1] != 0) {
                return -1;
            }
            // connect to dc2 by ip
            out.write(new byte[]{5, 1, 0, 1, (byte) 149, (byte) 154, (byte) 167, 51, 1, (byte) 187});
            out.flush();
            byte[] r = readFully(in, 4);
            if (r[0] != 5 || r[1] != 0) return -1;
            int skip = r[3] == 1 ? 4 : r[3] == 4 ? 16 : r[3] == 3 ? (readFully(in, 1)[0] & 0xff) : -1;
            if (skip < 0) return -1;
            readFully(in, skip + 2);
            return mtproto(in, out, null, 0xee, false) ? Math.max(1, elapsed(start)) : -1;
        } catch (Exception e) {
            return -1;
        }
    }

    // fake-tls answer: server hello, change cipher spec, one app data record, signed with the secret
    private static boolean readServerHello(InputStream in, byte[] key, byte[] clientDigest) throws IOException {
        byte[] head = readFully(in, 5);
        if ((head[0] & 0xff) != 0x16 || head[1] != 0x03 || head[2] != 0x03) return false;
        int len1 = ((head[3] & 0xff) << 8) | (head[4] & 0xff);
        byte[] part1 = readFully(in, len1);
        byte[] mid = readFully(in, 11);
        byte[] expect = {0x14, 0x03, 0x03, 0x00, 0x01, 0x01, 0x17, 0x03, 0x03};
        for (int i = 0; i < 9; i++) if (mid[i] != expect[i]) return false;
        int len2 = ((mid[9] & 0xff) << 8) | (mid[10] & 0xff);
        byte[] part2 = readFully(in, len2);

        byte[] all = concat(concat(head, part1), concat(mid, part2));
        if (all.length < 43) return false;
        byte[] got = Arrays.copyOfRange(all, 11, 43);
        Arrays.fill(all, 11, 43, (byte) 0);
        byte[] check = hmac(key, concat(clientDigest, all));
        return Arrays.equals(check, got);
    }

    // decrypted stream of the answer, unwrapping tls records if needed
    private static final class Reader {
        private final InputStream in;
        private final boolean tls;
        private final Cipher dec;
        private byte[] buf = new byte[0];

        Reader(InputStream in, boolean tls, Cipher dec) {
            this.in = in;
            this.tls = tls;
            this.dec = dec;
        }

        byte[] read(int n) throws IOException {
            while (buf.length < n) {
                byte[] chunk;
                if (tls) {
                    byte[] h = readFully(in, 5);
                    if ((h[0] & 0xff) != 0x17) throw new IOException("record");
                    chunk = readFully(in, ((h[3] & 0xff) << 8) | (h[4] & 0xff));
                } else {
                    chunk = readFully(in, n - buf.length);
                }
                buf = concat(buf, dec.update(chunk));
            }
            byte[] res = Arrays.copyOfRange(buf, 0, n);
            buf = Arrays.copyOfRange(buf, n, buf.length);
            return res;
        }
    }

    /* ---------- client hello, a port of tgnet's TLSHello.cpp ---------- */

    private static final class TlsHello {
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();
        private final List<Integer> scopes = new ArrayList<>();
        private final byte[] grease = new byte[8];
        private byte[] data;

        private TlsHello() {
            RANDOM.nextBytes(grease);
            for (int i = 0; i < 8; i++) grease[i] = (byte) ((grease[i] & 0xf0) + 0x0a);
            for (int i = 1; i < 8; i += 2) if (grease[i] == grease[i - 1]) grease[i] ^= 0x10;
        }

        static byte[] build(String domain) {
            TlsHello h = new TlsHello();
            h.s(0x16, 0x03, 0x01);
            h.begin();
            h.s(0x01, 0x00);
            h.begin();
            h.s(0x03, 0x03);
            h.zero(32);
            h.s(0x20);
            h.random(32);
            h.s(0x00, 0x20);
            h.grease(0);
            h.s(0x13, 0x01, 0x13, 0x02, 0x13, 0x03, 0xc0, 0x2b, 0xc0, 0x2f, 0xc0, 0x2c, 0xc0, 0x30, 0xcc, 0xa9,
                    0xcc, 0xa8, 0xc0, 0x13, 0xc0, 0x14, 0x00, 0x9c, 0x00, 0x9d, 0x00, 0x2f, 0x00, 0x35, 0x01, 0x00);
            h.begin();
            h.grease(2);
            h.s(0x00, 0x00);

            List<Runnable> ext = new ArrayList<>();
            ext.add(() -> {
                h.s(0x00, 0x00);
                h.begin();
                h.begin();
                h.s(0x00);
                h.begin();
                byte[] d = domain.getBytes();
                h.out.write(d, 0, Math.min(253, d.length));
                h.end();
                h.end();
                h.end();
            });
            ext.add(() -> h.s(0x00, 0x05, 0x00, 0x05, 0x01, 0x00, 0x00, 0x00, 0x00));
            ext.add(() -> {
                h.s(0x00, 0x0a, 0x00, 0x0c, 0x00, 0x0a);
                h.grease(4);
                h.s(0x11, 0xec, 0x00, 0x1d, 0x00, 0x17, 0x00, 0x18);
            });
            ext.add(() -> h.s(0x00, 0x0b, 0x00, 0x02, 0x01, 0x00));
            ext.add(() -> h.s(0x00, 0x0d, 0x00, 0x18, 0x00, 0x16, 0x09, 0x04, 0x09, 0x05, 0x09, 0x06, 0x04, 0x03,
                    0x08, 0x04, 0x04, 0x01, 0x05, 0x03, 0x08, 0x05, 0x05, 0x01, 0x08, 0x06, 0x06, 0x01));
            ext.add(() -> h.s(0x00, 0x10, 0x00, 0x0e, 0x00, 0x0c, 0x02, 0x68, 0x32, 0x08, 0x68, 0x74, 0x74, 0x70,
                    0x2f, 0x31, 0x2e, 0x31));
            ext.add(() -> h.s(0x00, 0x12, 0x00, 0x00));
            ext.add(() -> h.s(0x00, 0x17, 0x00, 0x00));
            ext.add(() -> h.s(0x00, 0x1b, 0x00, 0x03, 0x02, 0x00, 0x02));
            ext.add(() -> h.s(0x00, 0x23, 0x00, 0x00));
            ext.add(() -> {
                h.s(0x00, 0x2b, 0x00, 0x07, 0x06);
                h.grease(6);
                h.s(0x03, 0x04, 0x03, 0x03);
            });
            ext.add(() -> h.s(0x00, 0x2d, 0x00, 0x02, 0x01, 0x01));
            ext.add(() -> {
                h.s(0x00, 0x33, 0x04, 0xef, 0x04, 0xed);
                h.grease(4);
                h.s(0x00, 0x01, 0x00, 0x11, 0xec, 0x04, 0xc0);
                h.mlkem();
                h.k();
                h.s(0x00, 0x1d, 0x00, 0x20);
                h.k();
            });
            ext.add(() -> h.s(0x44, 0xcd, 0x00, 0x05, 0x00, 0x03, 0x02, 0x68, 0x32));
            ext.add(() -> {
                h.s(0xfe, 0x0d);
                h.begin();
                h.s(0x00, 0x00, 0x01, 0x00, 0x01);
                h.random(1);
                h.s(0x00, 0x20);
                h.k();
                h.begin();
                int[] sizes = {144, 176, 208, 240};
                h.random(sizes[RANDOM.nextInt(4)]);
                h.end();
                h.end();
            });
            ext.add(() -> h.s(0xff, 0x01, 0x00, 0x01, 0x00));
            Collections.shuffle(ext, RANDOM);
            for (Runnable r : ext) r.run();

            h.grease(3);
            h.s(0x00, 0x01, 0x00);
            // padding up to 517 bytes, like the real browser hello
            int length = h.out.size();
            if (length <= 513) {
                h.s(0x00, 0x15);
                h.begin();
                h.zero(513 - length);
                h.end();
            }
            h.end();
            h.end();
            h.end();
            return h.data;
        }

        private void s(int... bytes) {
            for (int b : bytes) out.write(b);
        }

        private void zero(int n) {
            out.write(new byte[n], 0, n);
        }

        private void random(int n) {
            byte[] b = new byte[n];
            RANDOM.nextBytes(b);
            out.write(b, 0, n);
        }

        private void grease(int seed) {
            out.write(grease[seed]);
            out.write(grease[seed]);
        }

        // x25519 public key. tgnet makes a real curve point, for a probe random bytes of the
        // same shape are enough, nobody on the way can tell without doing the math
        private void k() {
            byte[] b = new byte[32];
            RANDOM.nextBytes(b);
            b[31] &= 127;
            out.write(b, 0, 32);
        }

        private void mlkem() {
            byte[] key = new byte[1184];
            for (int i = 0; i < 384; i++) {
                int a = RANDOM.nextInt(3329), c = RANDOM.nextInt(3329);
                key[i * 3] = (byte) (a & 0xff);
                key[i * 3 + 1] = (byte) ((a >> 8) | ((c & 0x0f) << 4));
                key[i * 3 + 2] = (byte) (c >> 4);
            }
            byte[] tail = new byte[32];
            RANDOM.nextBytes(tail);
            System.arraycopy(tail, 0, key, 1152, 32);
            out.write(key, 0, key.length);
        }

        // scopes are 2-byte big endian lengths, filled in when the scope closes
        private void begin() {
            scopes.add(out.size());
            out.write(0);
            out.write(0);
        }

        private void end() {
            int at = scopes.remove(scopes.size() - 1);
            byte[] b = out.toByteArray();
            int size = b.length - at - 2;
            b[at] = (byte) ((size >> 8) & 0xff);
            b[at + 1] = (byte) (size & 0xff);
            out.reset();
            out.write(b, 0, b.length);
            data = b;
        }
    }

    /* ---------- helpers ---------- */

    static byte[] decodeSecret(String s) {
        if (s == null || s.isEmpty()) return null;
        boolean hex = s.length() % 2 == 0;
        for (int i = 0; hex && i < s.length(); i++) hex = Character.digit(s.charAt(i), 16) >= 0;
        if (hex) {
            byte[] b = new byte[s.length() / 2];
            for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
            return b;
        }
        return base64(s);
    }

    // url-safe or plain base64, padding optional. java.util.Base64 is api 26+, we support 23
    private static byte[] base64(String s) {
        String abc = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int acc = 0, bits = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            int v;
            if (c == '=') break;
            if (c == '-' || c == '+') v = 62;
            else if (c == '_' || c == '/') v = 63;
            else if ((v = abc.indexOf(c)) < 0) return null;
            acc = (acc << 6) | v;
            bits += 6;
            if (bits >= 8) {
                bits -= 8;
                out.write((acc >> bits) & 0xff);
            }
        }
        return out.toByteArray();
    }

    private static int elapsed(long startNanos) {
        return (int) ((System.nanoTime() - startNanos) / 1_000_000L);
    }

    private static byte[] readFully(InputStream in, int n) throws IOException {
        byte[] b = new byte[n];
        int off = 0;
        while (off < n) {
            int r = in.read(b, off, n - off);
            if (r < 0) throw new IOException("eof");
            off += r;
        }
        return b;
    }

    private static Cipher ctr(byte[] key, byte[] iv) throws Exception {
        Cipher c = Cipher.getInstance("AES/CTR/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
        return c;
    }

    private static byte[] sha256(byte[] a, byte[] b) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        md.update(a);
        md.update(b);
        return md.digest();
    }

    private static byte[] hmac(byte[] key, byte[] data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] r = Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, r, a.length, b.length);
        return r;
    }

    private static int le32(byte[] b, int off) {
        return (b[off] & 0xff) | ((b[off + 1] & 0xff) << 8) | ((b[off + 2] & 0xff) << 16) | ((b[off + 3] & 0xff) << 24);
    }

    private static void putLe32(byte[] b, int off, int v) {
        b[off] = (byte) v;
        b[off + 1] = (byte) (v >> 8);
        b[off + 2] = (byte) (v >> 16);
        b[off + 3] = (byte) (v >> 24);
    }

    private static void putLe64(byte[] b, int off, long v) {
        putLe32(b, off, (int) v);
        putLe32(b, off + 4, (int) (v >> 32));
    }
}

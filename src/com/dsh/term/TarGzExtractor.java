package com.dsh.term;

import android.system.ErrnoException;
import android.system.Os;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.zip.GZIPInputStream;

/**
 * 解 Ubuntu 根文件系统的 tar.gz。
 *
 * Android 私有目录禁止硬链接（link() 返回 EACCES），而 Ubuntu 26.04 的
 * coreutils 用硬链接做多调用二进制。这里把 tar 里的硬链接（type '1'）
 * 一律转成相对符号链接，效果与硬链接等价。
 */
final class TarGzExtractor {

    interface Progress {
        void onFile(String path);
    }

    private final Path root;

    TarGzExtractor(Path root) {
        this.root = root.toAbsolutePath().normalize();
    }

    void extract(File tarGz, Progress progress) throws IOException {
        try (InputStream in = new BufferedInputStream(
                new GZIPInputStream(new FileInputStream(tarGz), 1 << 16), 1 << 16)) {
            byte[] hdr = new byte[512];
            String paxPath = null, paxLink = null, paxSize = null;
            String longName = null, longLink = null;
            int count = 0;
            while (readBlock(in, hdr)) {
                if (isZero(hdr)) {
                    continue; // 结尾填充块
                }
                String name = str(hdr, 0, 100);
                String prefix = str(hdr, 345, 155);
                if (!prefix.isEmpty()) {
                    name = prefix + "/" + name;
                }
                long mode = oct(hdr, 100, 8);
                long size = oct(hdr, 124, 12);
                char type = (char) (hdr[156] & 0xff);
                String link = str(hdr, 157, 100);

                if (type == 'x') { // PAX 扩展头：覆盖下一条目
                    byte[] data = readData(in, size);
                    for (String line : new String(data, StandardCharsets.UTF_8).split("\n")) {
                        int sp = line.indexOf(' ');
                        int eq = line.indexOf('=');
                        if (sp < 0 || eq < 0 || eq < sp) {
                            continue;
                        }
                        String key = line.substring(sp + 1, eq);
                        String val = line.substring(eq + 1);
                        if (key.equals("path")) {
                            paxPath = val;
                        } else if (key.equals("linkpath")) {
                            paxLink = val;
                        } else if (key.equals("size")) {
                            paxSize = val;
                        }
                    }
                    continue;
                }
                if (type == 'g') { // 全局 PAX 头，忽略
                    skip(in, size);
                    continue;
                }
                if (type == 'L') {
                    longName = new String(readData(in, size), StandardCharsets.UTF_8);
                    continue;
                }
                if (type == 'K') {
                    longLink = new String(readData(in, size), StandardCharsets.UTF_8);
                    continue;
                }

                if (longName != null) {
                    name = longName;
                    longName = null;
                }
                if (longLink != null) {
                    link = longLink;
                    longLink = null;
                }
                if (paxPath != null) {
                    name = paxPath;
                    paxPath = null;
                }
                if (paxLink != null) {
                    link = paxLink;
                    paxLink = null;
                }
                if (paxSize != null) {
                    size = Long.parseLong(paxSize);
                    paxSize = null;
                }

                Path p = safe(name);
                if (type == 'x' || p == null) {
                    skip(in, size);
                    continue;
                }
                switch (type) {
                    case '5':
                        mkdirs(p);
                        skip(in, size);
                        break;
                    case '2':
                        symlink(p, link);
                        skip(in, size);
                        break;
                    case '1':
                        hardlinkAsSymlink(p, link);
                        skip(in, size);
                        break;
                    case '0':
                    default:
                        if (type == '0' || type == 0) {
                            writeFile(in, p, size, mode);
                        } else {
                            skip(in, size); // 设备节点、管道等跳过
                        }
                        break;
                }
                if (progress != null && (++count & 0x7f) == 0) {
                    progress.onFile(name);
                }
            }
        }
    }

    private Path safe(String name) {
        String n = name.replace('\\', '/');
        while (n.startsWith("./")) {
            n = n.substring(2);
        }
        while (n.startsWith("/")) {
            n = n.substring(1);
        }
        if (n.isEmpty() || n.equals(".")) {
            return null;
        }
        Path p = root.resolve(n).normalize();
        return p.startsWith(root) ? p : null;
    }

    private void mkdirs(Path p) throws IOException {
        if (p == null) {
            return;
        }
        Files.createDirectories(p);
    }

    private void writeFile(InputStream in, Path p, long size, long mode) throws IOException {
        mkdirs(p.getParent());
        Files.deleteIfExists(p);
        try (OutputStream out = new FileOutputStream(p.toFile())) {
            copy(in, out, size);
        }
        chmod(p, mode);
    }

    private void symlink(Path p, String target) throws IOException {
        mkdirs(p.getParent());
        Files.deleteIfExists(p);
        Files.createSymbolicLink(p, Paths.get(target));
    }

    private void hardlinkAsSymlink(Path p, String target) throws IOException {
        Path t = safe(target);
        if (t == null) {
            return;
        }
        mkdirs(p.getParent());
        Files.deleteIfExists(p);
        Path parent = p.getParent();
        Files.createSymbolicLink(p, parent == null ? t : parent.relativize(t));
    }

    private void chmod(Path p, long mode) {
        try {
            Os.chmod(p.toString(), (int) (mode & 0777));
        } catch (ErrnoException ignored) {
            // 权限位只影响执行/读写，失败不阻断解包
        }
    }

    private static boolean readBlock(InputStream in, byte[] hdr) throws IOException {
        int off = 0;
        while (off < 512) {
            int n = in.read(hdr, off, 512 - off);
            if (n < 0) {
                return false;
            }
            off += n;
        }
        return true;
    }

    private static byte[] readData(InputStream in, long size) throws IOException {
        byte[] data = new byte[(int) size];
        int off = 0;
        while (off < size) {
            int n = in.read(data, off, (int) size - off);
            if (n < 0) {
                throw new IOException("tar 数据截断");
            }
            off += n;
        }
        skipPadding(in, size);
        return data;
    }

    private static void copy(InputStream in, OutputStream out, long size) throws IOException {
        byte[] buf = new byte[65536];
        long left = size;
        while (left > 0) {
            int n = in.read(buf, 0, (int) Math.min(buf.length, left));
            if (n < 0) {
                throw new IOException("tar 数据截断");
            }
            out.write(buf, 0, n);
            left -= n;
        }
        skipPadding(in, size);
    }

    private static void skip(InputStream in, long size) throws IOException {
        long left = size;
        byte[] buf = new byte[65536];
        while (left > 0) {
            int n = in.read(buf, 0, (int) Math.min(buf.length, left));
            if (n < 0) {
                throw new IOException("tar 数据截断");
            }
            left -= n;
        }
        skipPadding(in, size);
    }

    private static void skipPadding(InputStream in, long size) throws IOException {
        long pad = (512 - (size % 512)) % 512;
        while (pad > 0) {
            long n = in.skip(pad);
            if (n <= 0) {
                throw new IOException("tar 填充截断");
            }
            pad -= n;
        }
    }

    private static String str(byte[] b, int off, int len) {
        int end = off;
        while (end < off + len && b[end] != 0) {
            end++;
        }
        return new String(b, off, end - off, StandardCharsets.UTF_8);
    }

    private static long oct(byte[] b, int off, int len) {
        long v = 0;
        boolean seen = false;
        for (int i = off; i < off + len; i++) {
            int c = b[i] & 0xff;
            if (c == 0 || c == ' ') {
                if (seen) {
                    break;
                }
                continue;
            }
            if (c < '0' || c > '7') {
                continue;
            }
            seen = true;
            v = (v << 3) + (c - '0');
        }
        return v;
    }

    private static boolean isZero(byte[] b) {
        for (byte x : b) {
            if (x != 0) {
                return false;
            }
        }
        return true;
    }
}

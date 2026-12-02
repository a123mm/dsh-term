package com.dsh.term;

import android.app.Activity;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.system.ErrnoException;
import android.system.Os;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.ViewGroup;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 独立 Linux 终端：首次启动下载 Ubuntu 26.04 根文件系统，
 * 之后用自带的 proot 启动系统、ttyd 提供终端，全屏 WebView 显示。
 * 不依赖任何其它 App。
 */
public class MainActivity extends Activity {

    // TUNA 有 WAF，会拦浏览器/Java 网络库的 UA；官方源做备用。
    private static final String[] ROOTFS_URLS = {
            "https://mirrors.tuna.tsinghua.edu.cn/ubuntu-cdimage/ubuntu-base/"
                    + "releases/26.04/release/ubuntu-base-26.04-base-arm64.tar.gz",
            "https://cdimage.ubuntu.com/ubuntu-base/"
                    + "releases/26.04/release/ubuntu-base-26.04-base-arm64.tar.gz",
    };
    private static final int PORT = 7682;
    private static final String TERM_URL = "http://127.0.0.1:" + PORT + "/";

    // tmux 开了 mouse 后 xterm 会关掉自带触摸滚动，这里把上下滑动翻译成滚轮事件
    private static final String TOUCH_JS =
            "(function(){if(window.__dshTouch)return;window.__dshTouch=1;"
                    + "var lastY=0,acc=0;"
                    + "function root(e){var t=e.target;return t&&t.closest?t.closest('.xterm'):null;}"
                    + "document.addEventListener('touchstart',function(e){"
                    + "if(e.touches.length!==1||!root(e))return;"
                    + "lastY=e.touches[0].clientY;acc=0;},{passive:true,capture:true});"
                    + "document.addEventListener('touchmove',function(e){"
                    + "if(e.touches.length!==1)return;var x=root(e);if(!x)return;"
                    + "var y=e.touches[0].clientY,cx=e.touches[0].clientX;acc+=lastY-y;lastY=y;"
                    + "while(acc>=36){acc-=36;fire(x,cx,y,-120);}"
                    + "while(acc<=-36){acc+=36;fire(x,cx,y,120);}"
                    + "},{passive:true,capture:true});"
                    + "function fire(el,cx,cy,dy){el.dispatchEvent(new WheelEvent('wheel',"
                    + "{deltaY:dy,deltaMode:0,clientX:cx,clientY:cy,bubbles:true,cancelable:true}));}"
                    + "})()";

    private final Handler ui = new Handler(Looper.getMainLooper());
    private TextView status;
    private ProgressBar bar;
    private LinearLayout box;

    private File files, rt, rootfs, tmp;
    private Process ttydProcess;
    // Activity 重建时进程不变，静态字段避免重复启动常驻 proot
    private static Process sessionHost;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        files = getFilesDir();
        // 目录名必须是 rt：libwebsockets.so 已被打补丁，按 .../files/rt 找事件循环插件
        rt = new File(files, "rt");
        rootfs = new File(files, "rootfs");
        tmp = new File(files, "tmp");
        tmp.mkdirs();
        buildSetupUi();
        startPrepare();
    }

    private void startPrepare() {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                prepare();
            }
        }, "prepare");
        t.start();
    }

    private void buildSetupUi() {
        status = new TextView(this);
        status.setTextColor(0xFFDDDDDD);
        status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        status.setGravity(Gravity.CENTER_VERTICAL);
        status.setText("准备运行环境……");

        bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(100);

        box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackgroundColor(0xFF111111);
        box.setGravity(Gravity.CENTER_VERTICAL);
        int pad = (int) (24 * getResources().getDisplayMetrics().density);
        box.setPadding(pad, pad, pad, pad);
        box.addView(status, new LinearLayout.LayoutParams(-1, -2));
        box.addView(bar, new LinearLayout.LayoutParams(-1, -2));
        setContentView(box);
    }

    private void setStatus(final String text) {
        ui.post(new Runnable() {
            @Override
            public void run() {
                status.setText(text);
            }
        });
    }

    /** 后台线程：准备运行时 → 系统 → 启动服务 → 显示终端。 */
    private void prepare() {
        try {
            ensureRuntime();

            if (!new File(rootfs, "bin/bash").exists()
                    || !new File(rootfs, "etc/os-release").exists()) {
                installRootfs();
            }

            ensureChinese();
            ensureTmux();
            ensureExtras();
            startSessionHost();

            if (!portOpen()) {
                setStatus("启动 Ubuntu……");
                startTtyd();
                waitPort(30000);
            }
            showTerminal();
        } catch (Exception e) {
            showError(e);
        }
    }

    /** 把打包进 APK 的 proot/ttyd 和依赖库放到私有目录并赋执行权限。 */
    private void ensureRuntime() throws IOException {
        File marker = new File(rt, "proot");
        if (marker.exists() && new File(rt, "ttyd").exists()) {
            return;
        }
        rt.mkdirs();
        String[] names = getAssets().list("runtime");
        if (names == null) {
            throw new IOException("APK 缺少 runtime 资源");
        }
        for (String name : names) {
            File out = new File(rt, name);
            try (InputStream in = getAssets().open("runtime/" + name);
                 OutputStream os = new FileOutputStream(out)) {
                copyStream(in, os);
            }
            exec(out, 0755);
        }
    }

    /** 首次启动：下载并解包 Ubuntu 根文件系统，配置 DNS 与 apt 源。 */
    private void installRootfs() throws IOException {
        File tgz = new File(files, "rootfs.tar.gz");
        setStatus("下载 Ubuntu 26.04 系统（约 35MB）……");
        ui.post(new Runnable() {
            @Override
            public void run() {
                bar.setIndeterminate(false);
            }
        });
        IOException last = null;
        for (String url : ROOTFS_URLS) {
            try {
                download(url, tgz);
                last = null;
                break;
            } catch (IOException e) {
                last = e;
                setStatus("下载失败（" + e.getMessage() + "），换镜像重试……");
            }
        }
        if (last != null) {
            throw last;
        }

        setStatus("解包系统（硬链接转符号链接）……");
        ui.post(new Runnable() {
            @Override
            public void run() {
                bar.setIndeterminate(true);
            }
        });
        Files.createDirectories(rootfs.toPath());
        new TarGzExtractor(rootfs.toPath()).extract(tgz, new TarGzExtractor.Progress() {
            @Override
            public void onFile(String path) {
                setStatus("解包：/" + path);
            }
        });
        if (!tgz.delete()) {
            tgz.deleteOnExit();
        }
        if (!new File(rootfs, "bin/bash").exists()) {
            throw new IOException("解包后找不到 /bin/bash");
        }
        configureRootfs();
    }

    private void configureRootfs() throws IOException {
        String codename = "resolute";
        File osRelease = new File(rootfs, "etc/os-release");
        if (osRelease.exists()) {
            for (String line : Files.readAllLines(osRelease.toPath(), StandardCharsets.UTF_8)) {
                if (line.startsWith("VERSION_CODENAME=")) {
                    codename = line.substring("VERSION_CODENAME=".length()).trim();
                }
            }
        }
        writeFile("etc/resolv.conf",
                "nameserver 223.5.5.5\nnameserver 119.29.29.29\n");
        writeFile("etc/hosts",
                "127.0.0.1 localhost\n::1 localhost\n");
        String suites = codename + " " + codename + "-updates "
                + codename + "-backports " + codename + "-security";
        writeFile("etc/apt/sources.list.d/ubuntu.sources",
                "Types: deb\n"
                        // base 镜像没有 CA 证书，https 会验签失败；apt 索引有 GPG 校验，http 安全
                        + "URIs: http://mirrors.tuna.tsinghua.edu.cn/ubuntu-ports/\n"
                        + "Suites: " + suites + "\n"
                        + "Components: main restricted universe multiverse\n"
                        + "Signed-By: /usr/share/keyrings/ubuntu-archive-keyring.gpg\n");
    }

    private void writeFile(String rel, String content) throws IOException {
        File f = new File(rootfs, rel);
        File parent = f.getParentFile();
        if (parent != null) {
            parent.mkdirs();
        }
        try (OutputStream os = new FileOutputStream(f)) {
            os.write(content.getBytes(StandardCharsets.UTF_8));
        }
    }

    /** 首次补装中文语言包并生成 zh_CN.UTF-8，成功后靠标记文件判断不再重复。 */
    private void ensureChinese() throws IOException {
        // locale-gen 在新版 glibc 里写进 locale-archive，用自定义标记判断是否装过
        if (new File(rootfs, "usr/lib/locale/zh_CN.done").exists()) {
            return;
        }
        setStatus("安装中文语言包（首次约 20-40MB，请让 App 保持在前台）……");
        int code = runProotBash("export DEBIAN_FRONTEND=noninteractive; "
                + "apt-get update -o Acquire::Retries=2 && "
                + "apt-get install -y locales language-pack-zh-hans-base ca-certificates && "
                + "locale-gen zh_CN.UTF-8 && update-locale LANG=zh_CN.UTF-8 LANGUAGE=zh_CN:zh && "
                + "apt-get update -o Acquire::Retries=2 && "
                + "touch /usr/lib/locale/zh_CN.done", "zhsetup.log", 15);
        if (code != 0) {
            throw new IOException("中文语言包安装失败（退出码 " + code + "）；"
                    + logTail(new File(files, "zhsetup.log"), 600));
        }
    }

    /** tmux 让 shell 在 WebView 断开后继续存活，切回前台能接回原会话。 */
    private void ensureTmux() throws IOException {
        if (new File(rootfs, "usr/bin/tmux").exists()) {
            return;
        }
        setStatus("安装 tmux（保持会话用）……");
        int code = runProotBash("export DEBIAN_FRONTEND=noninteractive; apt-get install -y tmux",
                "tmux-install.log", 10);
        if (code != 0 || !new File(rootfs, "usr/bin/tmux").exists()) {
            throw new IOException("tmux 安装失败（退出码 " + code + "）；"
                    + logTail(new File(files, "tmux-install.log"), 600));
        }
    }

    /** 幂等小配置：npm 国内镜像、tmux 鼠标滚动。 */
    private void ensureExtras() throws IOException {
        File npmrc = new File(rootfs, "root/.npmrc");
        if (!npmrc.exists()) {
            // pnpm/npm 默认源在国内经常拉不到包
            writeFile("root/.npmrc", "registry=https://registry.npmmirror.com/\n");
        }
        // mouse on：让注入的滑动手势转成的滚轮事件去滚 tmux 的回滚区
        writeFile("root/.tmux.conf",
                "set -g mouse on\nset -g history-limit 50000\n");
    }

    /** 在 proot 里跑一段 bash 脚本（rootfs 根目录），返回退出码。 */
    private int runProotBash(String script, String logName, int timeoutMinutes) throws IOException {
        List<String> cmd = prootArgs("/");
        cmd.addAll(Arrays.asList(
                "/usr/bin/env", "-i",
                "HOME=/root",
                "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
                "LANG=zh_CN.UTF-8",
                "LANGUAGE=zh_CN:zh",
                "/bin/bash", "-c", script));
        Process p = prootBuilder(cmd, logName).start();
        try {
            if (!p.waitFor(timeoutMinutes, java.util.concurrent.TimeUnit.MINUTES)) {
                p.destroy();
                throw new IOException("命令超时：" + logName);
            }
        } catch (InterruptedException e) {
            p.destroy();
            Thread.currentThread().interrupt();
            throw new IOException("命令被中断：" + logName);
        }
        return p.exitValue();
    }

    /**
     * 常驻的 proot 进程，只负责让 tmux 服务端（作为它的被跟踪子进程）一直存活。
     * proot 退出会失去路径翻译，所以这里用 sleep 把 proot 撑住。
     */
    private void startSessionHost() throws IOException {
        if (sessionHost != null && sessionHost.isAlive()) {
            return;
        }
        List<String> cmd = prootArgs("/root");
        cmd.addAll(Arrays.asList(
                "/usr/bin/env", "-i",
                "HOME=/root",
                "TERM=xterm-256color",
                "LANG=zh_CN.UTF-8",
                "LANGUAGE=zh_CN:zh",
                "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
                "/bin/bash", "-c",
                "tmux new-session -d -s ubuntu 2>/dev/null; exec sleep 100000000"));
        sessionHost = prootBuilder(cmd, "session.log").start();
    }

    /** proot 的基础参数：绑定系统目录、fake root。 */
    private List<String> prootArgs(String workdir) {
        return new ArrayList<String>(Arrays.asList(
                new File(rt, "proot").getAbsolutePath(),
                "--link2symlink", "-0",
                "-r", rootfs.getAbsolutePath(),
                "-b", "/dev", "-b", "/proc", "-b", "/sys",
                "-w", workdir));
    }

    /** 统一设置 proot 需要的环境变量，并把输出追加到 App 私有目录的日志。 */
    private ProcessBuilder prootBuilder(List<String> cmd, String logName) {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.environment().put("LD_LIBRARY_PATH", rt.getAbsolutePath());
        // proot 默认从 Termux 的 libexec 加载外部 loader，沙箱里读不到，必须指到自带副本
        pb.environment().put("PROOT_LOADER", new File(rt, "loader").getAbsolutePath());
        pb.environment().put("PROOT_LOADER_32", new File(rt, "loader32").getAbsolutePath());
        pb.environment().put("PROOT_TMP_DIR", tmp.getAbsolutePath());
        pb.environment().put("TMPDIR", tmp.getAbsolutePath());
        pb.environment().put("HOME", files.getAbsolutePath());
        pb.redirectErrorStream(true);
        pb.redirectOutput(ProcessBuilder.Redirect.appendTo(new File(files, logName)));
        return pb;
    }

    /** ttyd 提供真 PTY，内部执行 proot 拉起 Ubuntu 登录 shell。 */
    private void startTtyd() throws IOException {
        File ttyd = new File(rt, "ttyd");

        List<String> cmd = new ArrayList<String>(Arrays.asList(ttyd.getAbsolutePath()));
        cmd.addAll(Arrays.asList(
                "-i", "127.0.0.1",
                "-p", String.valueOf(PORT),
                "-W",
                "-t", "disableLeaveAlert=true"));
        cmd.addAll(prootArgs("/root"));
        // ttyd 断开时会 SIGHUP 子进程；跑在 tmux 里只是 detach，会话不丢
        cmd.addAll(Arrays.asList(
                "/usr/bin/env", "-i",
                "HOME=/root",
                "TERM=xterm-256color",
                "LANG=zh_CN.UTF-8",
                "LANGUAGE=zh_CN:zh",
                "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
                "/usr/bin/tmux", "-u", "new-session", "-A", "-s", "ubuntu"));

        ttydProcess = prootBuilder(cmd, "ttyd.log").start();
    }

    private boolean portOpen() {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress("127.0.0.1", PORT), 800);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private void waitPort(long timeoutMs) throws IOException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (portOpen()) {
                return;
            }
            if (ttydProcess != null && !ttydProcess.isAlive()) {
                break;
            }
            try {
                Thread.sleep(300);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        if (!portOpen()) {
            throw new IOException("终端服务启动失败，日志见 files/ttyd.log");
        }
    }

    private void showTerminal() {
        ui.post(new Runnable() {
            @Override
            public void run() {
                WebView web = new WebView(MainActivity.this);
                web.setBackgroundColor(Color.BLACK);
                WebSettings s = web.getSettings();
                s.setJavaScriptEnabled(true);
                s.setDomStorageEnabled(true);
                s.setMediaPlaybackRequiresUserGesture(false);
                s.setTextZoom(100);
                web.setWebViewClient(new WebViewClient() {
                    @Override
                    public void onPageFinished(WebView view, String url) {
                        view.evaluateJavascript(TOUCH_JS, null);
                    }
                });
                LinearLayout root = new LinearLayout(MainActivity.this);
                root.setOrientation(LinearLayout.VERTICAL);
                root.setBackgroundColor(Color.BLACK);
                root.addView(web, new LinearLayout.LayoutParams(-1, 0, 1f));
                root.addView(buildKeyBar(web), new LinearLayout.LayoutParams(-1, -2));
                setContentView(root);
                web.loadUrl(TERM_URL);
            }
        });
    }

    /** 底部按键条：WebView 里只有软键盘，ESC/Ctrl/Tab/方向键摸不到，这里补上。 */
    private LinearLayout buildKeyBar(final WebView web) {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setBackgroundColor(0xFF1A1A1A);
        String[] labels = {"ESC", "TAB", "^B", "^C", "^D", "←", "↑", "↓", "→"};
        String[] keys = {"Escape", "Tab", "b", "c", "d", "ArrowLeft", "ArrowUp", "ArrowDown", "ArrowRight"};
        int[] codes = {27, 9, 66, 67, 68, 37, 38, 40, 39};
        int h = (int) (getResources().getDisplayMetrics().density * 44 + 0.5f);
        for (int i = 0; i < labels.length; i++) {
            // ^B/^C/^D 是 Ctrl 组合键；ESC/TAB/方向键不带 Ctrl
            final boolean ctrl = labels[i].startsWith("^");
            final String key = keys[i];
            final int code = codes[i];
            Button b = new Button(this);
            b.setText(labels[i]);
            b.setTextSize(13);
            b.setTextColor(0xFFDDDDDD);
            b.setAllCaps(false);
            b.setMinWidth(0);
            b.setMinimumWidth(0);
            b.setMinHeight(0);
            b.setMinimumHeight(0);
            b.setPadding(0, 0, 0, 0);
            b.setOnClickListener(new android.view.View.OnClickListener() {
                @Override
                public void onClick(android.view.View v) {
                    sendKey(web, key, code, ctrl);
                }
            });
            bar.addView(b, new LinearLayout.LayoutParams(0, h, 1f));
        }
        return bar;
    }

    /** 往 ttyd 页面里 xterm 的隐藏 textarea 派发合成 keydown，让 xterm 转成终端数据发出。 */
    private void sendKey(WebView web, String key, int code, boolean ctrl) {
        String js = "(function(){"
                + "var t=document.querySelector('.xterm-helper-textarea');"
                + "if(!t){var a=document.querySelectorAll('textarea');t=a[a.length-1];}"
                + "if(!t)return;"
                + "var e=new KeyboardEvent('keydown',{key:" + org.json.JSONObject.quote(key)
                + ",code:" + org.json.JSONObject.quote(key)
                + ",bubbles:true,cancelable:true,ctrlKey:" + ctrl + "});"
                + "try{Object.defineProperty(e,'keyCode',{get:function(){return " + code + ";}});"
                + "Object.defineProperty(e,'which',{get:function(){return " + code + ";}});}catch(x){}"
                + "t.dispatchEvent(e);"
                + "})()";
        web.evaluateJavascript(js, null);
    }

    private void showError(Exception e) {
        String msg = e.getMessage() == null ? e.toString() : e.getMessage();
        String tail = logTail(new File(files, "ttyd.log"), 600);
        if (!tail.isEmpty()) {
            msg = msg + "\n\n" + tail;
        }
        final String text = msg;
        ui.post(new Runnable() {
            @Override
            public void run() {
                bar.setIndeterminate(false);
                status.setText("出错了：" + text + "\n\n检查网络后点下面重试。");
                if (box.getChildCount() < 3) {
                    Button retry = new Button(MainActivity.this);
                    retry.setText("重试");
                    retry.setOnClickListener(new android.view.View.OnClickListener() {
                        @Override
                        public void onClick(android.view.View v) {
                            box.removeViewAt(2);
                            bar.setIndeterminate(true);
                            startPrepare();
                        }
                    });
                    box.addView(retry, new LinearLayout.LayoutParams(-2, -2));
                }
            }
        });
    }

    /** 读日志末尾，失败时展示给用户排错。 */
    private static String logTail(File f, int max) {
        if (!f.exists() || f.length() == 0) {
            return "";
        }
        try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f, "r")) {
            long len = raf.length();
            int n = (int) Math.min(len, max);
            raf.seek(len - n);
            byte[] buf = new byte[n];
            raf.readFully(buf);
            String s = new String(buf, StandardCharsets.UTF_8);
            int nl = s.indexOf('\n');
            if (len > n && nl >= 0) {
                s = s.substring(nl + 1);
            }
            return s.trim();
        } catch (IOException e) {
            return "";
        }
    }

    private void download(String url, File dst) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestProperty("User-Agent", "Java/17.0");
        c.setConnectTimeout(30000);
        c.setReadTimeout(60000);
        c.setInstanceFollowRedirects(true);
        try {
            int code = c.getResponseCode();
            if (code != 200) {
                throw new IOException("HTTP " + code);
            }
            long total = c.getContentLengthLong();
            try (InputStream in = c.getInputStream();
                 OutputStream out = new FileOutputStream(dst)) {
                byte[] buf = new byte[65536];
                long done = 0;
                int last = -1;
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    done += n;
                    if (total > 0) {
                        int pct = (int) (done * 100 / total);
                        if (pct != last) {
                            last = pct;
                            final int show = pct;
                            ui.post(new Runnable() {
                                @Override
                                public void run() {
                                    bar.setProgress(show);
                                    status.setText("下载 Ubuntu 26.04 系统 " + show + "%");
                                }
                            });
                        }
                    }
                }
            }
        } finally {
            c.disconnect();
        }
    }

    private static void copyStream(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[65536];
        int n;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
        }
    }

    private static void exec(File f, int mode) {
        f.setExecutable(true, false);
        try {
            Os.chmod(f.getAbsolutePath(), mode);
        } catch (ErrnoException ignored) {
            // setExecutable 已尽力；失败留给启动时报错
        }
    }

    @Override
    public void onBackPressed() {
        finish();
    }
}

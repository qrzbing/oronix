package today.honkai.oronix.ui;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;

/**
 * Pure-JVM catalog builder and bilingual multi-token search engine for Oronix's Global Settings.
 * Indexes all top-level settings and deep sub-settings with bilingual aliases and technical terms.
 */
public final class SettingsSearchLogic {
    public static final String TARGET_THEME = "theme";
    public static final String TARGET_APP_LANG = "app_lang";
    public static final String TARGET_STATUS_BAR = "status_bar";
    public static final String TARGET_CUTOUT = "cutout";
    public static final String TARGET_EXT_DISPLAY = "ext_display";
    public static final String TARGET_AQUICAST = "aquicast";
    public static final String TARGET_INPUT_CONTROLS = "input_controls";
    public static final String TARGET_KEYBINDINGS = "keybindings";
    public static final String TARGET_IME_MODE = "ime_mode";
    public static final String TARGET_BACK_MODE = "back_mode";
    public static final String TARGET_GAMEPAD = "gamepad";
    public static final String TARGET_BINDS = "binds";
    public static final String TARGET_LANG = "lang";
    public static final String TARGET_NETWORK = "network";
    public static final String TARGET_FILE_DIALOG = "file_dialog";
    public static final String TARGET_TEMPLATES = "templates";
    public static final String TARGET_MIRRORS = "mirrors";
    public static final String TARGET_SOURCES = "sources";
    public static final String TARGET_STORAGE = "storage";
    public static final String TARGET_BACKUP = "backup";
    public static final String TARGET_GPU_DRIVERS = "gpu_drivers";
    public static final String TARGET_COMPONENTS = "components";
    public static final String TARGET_USB = "usb";
    public static final String TARGET_UPDATES = "updates";
    public static final String TARGET_GUEST_TURNIP = "guest_turnip";
    public static final String TARGET_HOST_TURNIP = "host_turnip";
    public static final String TARGET_HUD = "hud";
    public static final String TARGET_COMPAT = "compat";
    public static final String TARGET_VK_ICD = "vk_icd";
    public static final String TARGET_TASKS = "tasks";
    public static final String TARGET_AUDIO = "audio";
    public static final String TARGET_PERMISSIONS = "permissions";
    public static final String TARGET_RELIABILITY = "reliability";
    public static final String TARGET_LOGS = "logs";
    public static final String TARGET_RESTART_WL = "restart_wl";
    public static final String TARGET_ABOUT = "about";

    private SettingsSearchLogic() {}

    public static final class Entry {
        public final String targetId;
        public final String groupTitle;
        public final String title;
        public final String subtitle;
        public final String keywords;

        public Entry(String targetId, String groupTitle, String title, String subtitle, String keywords) {
            this.targetId = targetId != null ? targetId : "";
            this.groupTitle = groupTitle != null ? groupTitle : "";
            this.title = title != null ? title : "";
            this.subtitle = subtitle != null ? subtitle : "";
            this.keywords = keywords != null ? keywords : "";
        }
    }

    private static final class ScoredEntry {
        final Entry entry;
        final int score;
        final int index;

        ScoredEntry(Entry entry, int score, int index) {
            this.entry = entry;
            this.score = score;
            this.index = index;
        }
    }

    /** Null-safe trim, lowercase (Locale.ROOT), and collapse consecutive whitespace into single spaces. */
    public static String normalizeQuery(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        String lower = raw.toLowerCase(Locale.ROOT);
        StringBuilder sb = new StringBuilder(lower.length());
        boolean prevSpace = true;
        for (int i = 0; i < lower.length(); i++) {
            char c = lower.charAt(i);
            if (Character.isWhitespace(c)) {
                if (!prevSpace) {
                    sb.append(' ');
                    prevSpace = true;
                }
            } else {
                sb.append(c);
                prevSpace = false;
            }
        }
        int len = sb.length();
        if (len > 0 && sb.charAt(len - 1) == ' ') {
            sb.setLength(len - 1);
        }
        return sb.toString();
    }

    /**
     * Multi-token AND search across title, groupTitle, subtitle, and keywords with deterministic
     * ranking (exact > prefix > substring > per-token field bonuses) and stable catalog-order tie-breaking.
     */
    public static List<Entry> search(String rawQuery, List<Entry> catalog) {
        String normQuery = normalizeQuery(rawQuery);
        if (normQuery.isEmpty() || catalog == null || catalog.isEmpty()) {
            return Collections.emptyList();
        }
        String[] tokens = normQuery.split(" ");
        List<ScoredEntry> matches = new ArrayList<>();
        for (int i = 0; i < catalog.size(); i++) {
            Entry e = catalog.get(i);
            if (e == null) continue;
            String titleLower = e.title.toLowerCase(Locale.ROOT);
            String groupLower = e.groupTitle.toLowerCase(Locale.ROOT);
            String subLower = e.subtitle.toLowerCase(Locale.ROOT);
            String kwLower = e.keywords.toLowerCase(Locale.ROOT);

            int tokenScore = 0;
            boolean allMatched = true;
            for (String tok : tokens) {
                boolean inTitle = titleLower.contains(tok);
                boolean inSub = subLower.contains(tok);
                boolean inKw = kwLower.contains(tok);
                boolean inGroup = groupLower.contains(tok);
                if (!inTitle && !inSub && !inKw && !inGroup) {
                    allMatched = false;
                    break;
                }
                if (inTitle) tokenScore += 15;
                if (inSub) tokenScore += 8;
                if (inKw) tokenScore += containsWholeWord(kwLower, tok) ? 7 : 6;
                if (inGroup && !inTitle) tokenScore += 4;
            }
            if (!allMatched) continue;

            int score = tokenScore;
            if (titleLower.equals(normQuery)) {
                score += 100;
            }
            if (titleLower.startsWith(normQuery)) {
                score += 60;
            }
            if (titleLower.contains(normQuery)) {
                score += 40;
            }
            matches.add(new ScoredEntry(e, score, i));
        }

        if (matches.isEmpty()) return Collections.emptyList();
        matches.sort((a, b) -> {
            int cmp = Integer.compare(b.score, a.score);
            return cmp != 0 ? cmp : Integer.compare(a.index, b.index);
        });
        List<Entry> out = new ArrayList<>(matches.size());
        for (ScoredEntry se : matches) {
            out.add(se.entry);
        }
        return Collections.unmodifiableList(out);
    }

    private static boolean containsWholeWord(String text, String token) {
        int tLen = token.length();
        int len = text.length();
        if (tLen == 0 || tLen > len) return false;
        int from = 0;
        while (true) {
            int idx = text.indexOf(token, from);
            if (idx < 0) return false;
            boolean startOk = idx == 0 || Character.isWhitespace(text.charAt(idx - 1));
            int end = idx + tLen;
            boolean endOk = end == len || Character.isWhitespace(text.charAt(end));
            if (startOk && endOk) return true;
            from = idx + 1;
        }
    }

    /** Joins group title and subtitle with a single right angle quotation mark (›). */
    public static String formatBreadcrumb(String groupTitle, String subtitle) {
        String g = groupTitle != null ? groupTitle.trim() : "";
        String s = subtitle != null ? subtitle.trim() : "";
        if (!g.isEmpty() && !s.isEmpty()) {
            return g + " \u203a " + s;
        }
        return !g.isEmpty() ? g : s;
    }

    /**
     * Builds the default Global Settings catalog covering all 34 primary targets plus deep sub-settings
     * across the 7 Global Settings sections, with bilingual new and legacy aliases.
     * Top-level settings are placed first so ties favor primary destinations, while deep sub-settings
     * rank above parent rows whenever a query directly matches the sub-setting title.
     */
    public static List<Entry> buildDefaultCatalog(boolean api31Plus, boolean api33Plus) {
        List<Entry> entries = new ArrayList<>(78);

        String secAppearance = I18n.t(S.main_sec_appearance_only);
        String secWindow = I18n.t(S.main_sec_window_display);
        String secInput = I18n.t(S.main_sec_input_keyboard);
        String secComponents = I18n.t(S.main_sec_components_ext);
        String secNetSources = I18n.t(S.main_sec_net_sources);
        String secDefaultsData = I18n.t(S.main_sec_defaults_data);
        String secServiceAbout = I18n.t(S.main_sec_service_about);

        /* ======================== TOP-LEVEL SETTINGS (ALL 34 TARGETS) ======================== */

        /* 1. Appearance */
        entries.add(new Entry(
            TARGET_THEME, secAppearance, I18n.t(S.main_set_theme),
            I18n.t(S.common_follow_system) + " / " + I18n.t(S.distro_theme_light) + " / " + I18n.t(S.distro_theme_dark),
            "theme dark light night mode 主题 深色 浅色 暗黑 夜间 模式"));
        entries.add(new Entry(
            TARGET_APP_LANG, secAppearance, I18n.t(S.main_set_app_lang),
            I18n.t(S.main_set_app_lang_sub),
            "app language ui i18n english chinese 应用 语言 界面 中文 英文"));

        /* 2. Window & Display */
        entries.add(new Entry(
            TARGET_STATUS_BAR, secWindow, I18n.t(S.main_set_status_bar),
            I18n.t(S.main_set_status_bar_sub),
            "status bar fullscreen hide landscape 状态栏 全屏 隐藏 横屏"));
        entries.add(new Entry(
            TARGET_CUTOUT, secWindow, I18n.t(S.main_set_cutout),
            I18n.t(S.main_set_cutout_sub),
            "cutout notch punch hole camera safe inset dp 挖孔 刘海 避让 铺满 异形屏"));
        entries.add(new Entry(
            TARGET_EXT_DISPLAY, secWindow, I18n.t(S.main_set_ext_display),
            I18n.t(S.main_set_ext_display_short),
            "external display monitor usb-c hdmi dp dex presentation projection oled dim resolution hidpi 1080p 4k stylus pen tablet 外接 显示器 投屏 扩展屏 分辨率 缩放 暗屏 数位板 手写笔"));
        entries.add(new Entry(
            TARGET_AQUICAST, secWindow, I18n.t(S.main_set_aquicast),
            I18n.t(S.main_set_aquicast_short),
            "aquicast cast stream streaming browser vr xr quest niri webcodecs codec h264 hevc mse 1080p 4k lan tailscale https origin 串流 投屏 浏览器 局域网 编码 分辨率 反代 远程 启动器"));

        /* 3. Input & Keyboard */
        entries.add(new Entry(
            TARGET_INPUT_CONTROLS, secInput, I18n.t(S.main_set_input_controls),
            I18n.t(S.main_set_input_controls_sub),
            "touch trackpad touchpad pointer cursor sensitivity natural scroll tap click modifier rail mmb three finger gesture 触控 触控板 指针 灵敏度 自然滚动 轻触 修饰条 修饰键条 三指 中键 手势"));
        entries.add(new Entry(
            TARGET_KEYBINDINGS, secInput, I18n.t(S.main_set_keybindings),
            I18n.t(S.main_set_keybindings_short),
            "hardware physical keyboard keybinding shortcuts hotkey remap capslock esc super win ctrl alt unlock pointer keybridge 实体键盘 物理键盘 键盘 快捷键 热键 组合键 改键 重映射 解锁鼠标 开始菜单"));
        entries.add(new Entry(
            TARGET_IME_MODE, secInput, I18n.t(S.main_set_ime_mode),
            I18n.t(S.main_set_ime_mode_sub),
            "ime soft keyboard on-screen virtual resize overlay layout physical hardware direct latch dismiss auto popup candidate 软键盘 屏幕键盘 输入法 压缩窗口 悬浮覆盖 实体键盘 直通 锁存 候选条 自动弹出"));
        entries.add(new Entry(
            TARGET_BACK_MODE, secInput, I18n.t(S.main_set_back_mode),
            I18n.t(S.main_set_back_mode_sub),
            "back button gesture esc xf86back close background double press popup 返回键 返回手势 退出 后台 双击关闭"));
        entries.add(new Entry(
            TARGET_GAMEPAD, secInput, I18n.t(S.main_set_gamepad),
            I18n.t(S.main_set_gamepad_sub),
            "gamepad controller joystick evdev rumble vibration force feedback sdl bluetooth usb 手柄 控制器 摇杆 震动 力反馈"));

        /* 4. Components, Drivers & Extensions */
        entries.add(new Entry(
            TARGET_GPU_DRIVERS, secComponents, I18n.t(S.main_set_gpu_drivers),
            "Turnip / PanVK / System Vulkan",
            "gpu driver drivers turnip panvk mesa vulkan system vulkan dmabuf host guest adreno mali freedreno bionic flake 宿主驱动 客体驱动 宿主 客体 驱动 显卡 图形"));
        entries.add(new Entry(
            TARGET_COMPONENTS, secComponents, I18n.t(S.main_set_components),
            I18n.t(S.main_set_components_sub),
            "components extensions hub plugins companion oronix desktop keybridge usbbridge aquicast web client guest base runtime bases app compat rules recipes apk self update 组件 扩展 扩展插件 桌面扩展 伴侣 基础环境 底座 兼容规则 应用兼容 主程序 更新"));
        entries.add(new Entry(
            TARGET_USB, secComponents, I18n.t(S.main_set_usb),
            I18n.t(S.setsec_usb_sub),
            "usb usbbridge libusb fastboot adb dfu dfu-util openocd stlink jtag esp32 esptool flasher serial otg termux-usb oronix-usb /dev/bus/usb /mnt/usb flash drive external ssd dolphin dualsense switch pro sdl hid hidapi libusb hid 烧录 刷机 串口 外设 透传 调试器 u盘 移动硬盘 usb存储 可移动存储 文件管理器 体感 陀螺仪"));
        entries.add(new Entry(
            TARGET_COMPAT, secComponents, I18n.t(S.main_set_compat_render),
            I18n.t(S.main_set_compat_render_sub),
            "render rendering compatibility zink opengl gles kopper vgbm drm gbm glycin bwrap browser electron sandbox clipboard data control 渲染 兼容 沙盒 剪贴板"));
        entries.add(new Entry(
            TARGET_VK_ICD, secComponents, I18n.t(S.main_set_vk_icd),
            I18n.t(S.setsec_vk_sub),
            "vulkan icd json vk_driver_files driver path 驱动 配置 路径"));
        entries.add(new Entry(
            TARGET_UPDATES, secComponents, I18n.t(S.main_set_updates),
            I18n.t(S.main_set_updates_sub),
            "update updates settings policy auto check wifi unmetered cooldown skipped version 更新设置 自动检查更新 自动更新 检查更新 仅wifi 跳过版本"));

        /* 5. Network, Mirrors & Sources */
        entries.add(new Entry(
            TARGET_NETWORK, secNetSources, I18n.t(S.main_set_network),
            I18n.t(S.setsec_net_sub),
            "network proxy http https vpn github acceleration prefix token pat rate limit api 网络与代理 网络 代理 加速 令牌 限额"));
        entries.add(new Entry(
            TARGET_MIRRORS, secNetSources, I18n.t(S.main_set_mirrors_caches),
            I18n.t(S.main_set_mirrors) + " \u00b7 " + I18n.t(S.mirror_subtitle),
            "mirrors mirror primary binary cache caches tuna ustc bfsu nju cernet official substituter attic cachix user-agent 镜像源 主镜像源 镜像 二进制缓存 缓存 加速"));
        entries.add(new Entry(
            TARGET_SOURCES, secNetSources, I18n.t(S.main_set_pkg_tpl_sources),
            I18n.t(S.source_subtitle),
            "package template sources source channels channel nixpkgs flake nur store index custom template catalog 软件源 模板源 软件包源 频道 商店 索引 模板目录"));
        entries.add(new Entry(
            TARGET_TEMPLATES, secNetSources, I18n.t(S.main_set_presets_templates),
            I18n.t(S.inst_manage_apply_tpl_sub),
            "template templates preset presets official quick start bundle catalog 预设与模板 官方预设 模板 预设 精选 软件组合"));

        /* 6. Instance Defaults & Data */
        entries.add(new Entry(
            TARGET_BINDS, secDefaultsData, I18n.t(S.main_set_binds),
            I18n.t(S.setsec_binds_global_sub),
            "binds bind mounts mount sdcard downloads fonts folder directory host guest 绑定挂载 绑定 挂载 目录 字体"));
        entries.add(new Entry(
            TARGET_LANG, secDefaultsData, I18n.t(S.main_set_lang),
            I18n.t(S.setsec_lang_sub),
            "locale lang utf-8 zh_cn en_us posix glibc locales 语言环境 区域 编码"));
        entries.add(new Entry(
            TARGET_FILE_DIALOG, secDefaultsData, I18n.t(S.main_set_file_dialog),
            I18n.t(S.setsec_file_dialog_sub),
            "file dialog picker chooser saf portal zenity kdialog open save 文件对话框 文件选择器 文件 对话框 选择器"));
        entries.add(new Entry(
            TARGET_STORAGE, secDefaultsData, I18n.t(S.main_set_storage),
            I18n.t(S.setsec_stor_sub),
            "storage cache disk space usage bootstrap shared /nix store gc garbage collect clean rootfs 存储 缓存 空间 占用 引导 共享 清理 垃圾回收"));
        entries.add(new Entry(
            TARGET_BACKUP, secDefaultsData, I18n.t(S.setsec_backup_title),
            I18n.t(S.setsec_backup_main_sub),
            "backup restore export import sync json saf syncthing nextcloud github url migrate 备份 恢复 导出 导入 同步 迁移"));

        /* 7. Service, Permissions & About */
        entries.add(new Entry(
            TARGET_TASKS, secServiceAbout, I18n.t(S.main_set_conn_status),
            I18n.t(S.tasks_empty_sub),
            "running tasks windows terminals background processes status 连接状态 运行任务 窗口 终端 后台进程"));
        entries.add(new Entry(
            TARGET_AUDIO, secServiceAbout, I18n.t(S.main_set_audio),
            I18n.t(S.main_set_audio_sub),
            "audio sound pulseaudio aaudio focus duck mute mic microphone record voice 音频 声音 焦点 静音 麦克风 录音 语音"));
        entries.add(new Entry(
            TARGET_PERMISSIONS, secServiceAbout, I18n.t(S.main_set_permissions),
            I18n.t(S.setsec_perm_page_sub),
            "permissions storage all files notifications battery optimization keep alive background shortcut 权限 存储 文件 通知 电池 防杀 后台 保活 快捷方式"));
        entries.add(new Entry(
            TARGET_RELIABILITY, secServiceAbout,
            I18n.t(api31Plus ? S.main_set_phantom : S.rel_page_title),
            I18n.t(api31Plus ? S.main_set_phantom_sub : S.rel_page_sub),
            "phantom process limit 32 child process sigkill 137 adb developer options oom lmkd wakelock diagnostics report 子进程 幽灵进程 限制 后台防杀 32 进程 崩溃 诊断 报告 唤醒锁"));
        entries.add(new Entry(
            TARGET_HUD, secServiceAbout, I18n.t(S.main_set_hud),
            I18n.t(S.main_set_hud_sub),
            "debug hud fps frame rate performance overlay gpu path dmabuf shm ime state cursor bounds inspector api 29 30 32 simulate 调试 调试与浮窗 调试浮窗 性能 浮窗 帧率 监控 输入法 光标 框 模拟低版本"));
        entries.add(new Entry(
            TARGET_LOGS, secServiceAbout, I18n.t(S.main_set_all_logs),
            I18n.t(S.main_set_all_logs_short),
            "logs logcat wayland event app output export debug 日志 事件 输出 调试"));
        entries.add(new Entry(
            TARGET_RESTART_WL, secServiceAbout, I18n.t(S.main_set_restart_wl),
            I18n.t(S.main_set_restart_wl_short),
            "restart wayland compositor graphics window reset crash 重启 图形服务 合成器 窗口异常"));
        entries.add(new Entry(
            TARGET_ABOUT, secServiceAbout, I18n.t(S.main_set_about),
            I18n.t(S.main_set_about_short),
            "about oronix version github telegram sponsor donate kernel pid janux runtime open source repo 关于 版本 开源仓库 反馈 赞助 打赏 宿主内核 进程 运行环境"));

        /* ======================== DEEP SUB-SETTINGS ======================== */

        /* External Display sub-settings */
        String grpExt = I18n.t(S.main_set_ext_display);
        entries.add(new Entry(
            TARGET_EXT_DISPLAY, grpExt, I18n.t(S.setsec_ext_sec_hw_kbd),
            I18n.t(S.setsec_ext_hw_kbd_direct_title),
            "external display physical keyboard direct ime monitor 外接 实体键盘 投屏 直通 外屏"));
        entries.add(new Entry(
            TARGET_EXT_DISPLAY, grpExt, I18n.t(S.setsec_ext_sec_tablet),
            I18n.t(S.setsec_ext_tablet_mode_sub),
            "graphics tablet stylus pen drawing palm rejection left handed proportion reticle 数位板 手写笔 绘图 防误触 压感 左手"));
        entries.add(new Entry(
            TARGET_EXT_DISPLAY, grpExt, I18n.t(S.setsec_ext_sec_res),
            I18n.t(S.setsec_ext_oled_dim_title),
            "resolution scaling 720p 1080p 2k 4k hidpi oled burn-in dim auto project dex 分辨率 缩放 暗屏 防烧屏 自动投屏 停靠栏"));

        /* Touch & Trackpad sub-settings */
        String grpInput = I18n.t(S.main_set_input_controls);
        entries.add(new Entry(
            TARGET_INPUT_CONTROLS, grpInput, I18n.t(S.setsec_input_trackpad_sec),
            I18n.t(S.setsec_input_mode_trackpad_title),
            "trackpad relative cursor sensitivity natural scrolling tap click 触控板 相对触控板 灵敏度 自然滚动 右键 中键"));
        entries.add(new Entry(
            TARGET_INPUT_CONTROLS, grpInput, I18n.t(S.setsec_input_rail_title),
            I18n.t(S.setsec_input_rail_sec),
            "modifier rail pill ctrl shift alt esc mmb middle click blender edge dock 修饰条 修饰键条 悬浮药丸 中键 停靠"));
        entries.add(new Entry(
            TARGET_INPUT_CONTROLS, grpInput, I18n.t(S.setsec_input_three_finger_title),
            I18n.t(S.setsec_input_gesture_sec),
            "three finger 3-finger mmb middle button drag gesture 三指 中键 拖动 手势"));

        /* Input Method (IME) sub-settings */
        String grpIme = I18n.t(S.main_set_ime_mode);
        entries.add(new Entry(
            TARGET_IME_MODE, grpIme, I18n.t(S.setsec_ime_sec_hw_kbd),
            I18n.t(S.setsec_ime_hw_kbd_direct_title),
            "physical hardware keyboard local direct passthrough android ime bridge xr desktop 本机 实体键盘 物理键盘 直通 输入法桥接"));
        entries.add(new Entry(
            TARGET_IME_MODE, grpIme, I18n.t(S.distro_ime_pan),
            I18n.t(S.setsec_ime_sec_layout),
            "pan follow caret cursor shift view keyboard covers text menu closes resize overlay 平移 跟随光标 上移 键盘挡住 菜单消失 悬浮覆盖"));
        entries.add(new Entry(
            TARGET_IME_MODE, grpIme, I18n.t(S.setsec_ime_sec_auto_popup),
            I18n.t(S.setsec_ime_auto_show_focus_title) + " \u00b7 " + I18n.t(S.setsec_ime_auto_show_tap_title)
                + " \u00b7 " + I18n.t(S.setsec_ime_auto_show_manual_title),
            "soft keyboard auto show popup touch focus tap manual threshold 软键盘 自动弹出 触屏 焦点 点击 手动 时机"));
        entries.add(new Entry(
            TARGET_IME_MODE, grpIme, I18n.t(S.setsec_ime_hw_auto_show_title),
            I18n.t(S.setsec_ime_sec_compat),
            "hardware physical keyboard ime window candidate bar xime gboard auto show 实体键盘 候选条 候选项 输入法窗口 自动请求"));
        entries.add(new Entry(
            TARGET_IME_MODE, grpIme, I18n.t(S.setsec_ime_sec_floating_btn),
            I18n.t(S.setsec_ime_btn_tap_title) + " \u00b7 " + I18n.t(S.setsec_ime_btn_long_title),
            "floating button tap long press action menu ime picker switch keyboard 悬浮按钮 悬浮键盘 点按 长按 菜单 切换输入法"));
        entries.add(new Entry(
            TARGET_IME_MODE, grpIme, I18n.t(S.setsec_ime_sec_dismiss),
            I18n.t(S.setsec_ime_dismiss_latch_title),
            "ime dismiss latch auto reset restore bridge direct passthrough 锁存 保持直通 切框恢复 手动切换"));
        entries.add(new Entry(
            TARGET_IME_MODE, grpIme, I18n.t(S.setsec_ime_switch_toast_title),
            I18n.t(S.setsec_ime_sec_feedback),
            "ime switch toast notification indicator current input method 切换输入法 提示 通知"));

        /* Debug Overlay sub-settings */
        String grpHud = I18n.t(S.main_set_hud);
        entries.add(new Entry(
            TARGET_HUD, grpHud, I18n.t(S.setsec_hud_ime_state_title),
            I18n.t(S.setsec_hud_ime_overlay_title),
            "debug overlay ime state inspector cursor rect bounds highlight translucent logcat trace log 调试浮窗 输入法状态 光标框 可视化 半透明 日志 状态机"));

        /* Hardware Keyboard & Shortcuts sub-settings */
        String grpKbd = I18n.t(S.main_set_keybindings);
        entries.add(new Entry(
            TARGET_KEYBINDINGS, grpKbd, I18n.t(S.setsec_kbd_sec_remap),
            I18n.t(S.setsec_kbd_remap_caps_sub),
            "remap capslock esc grave backtick right alt ctrl super win vim 改键 重映射 大写锁定 反引号"));
        entries.add(new Entry(
            TARGET_KEYBINDINGS, grpKbd, I18n.t(S.setsec_kb_companion_title),
            I18n.t(S.setsec_kb_scope_sec),
            "keybridge companion accessibility alt+tab super win intercept scope 伴侣 无障碍 拦截 系统快捷键"));

        /* GPU Drivers & Components Hub sub-settings */
        String grpGpu = I18n.t(S.main_set_gpu_drivers);
        entries.add(new Entry(
            TARGET_GPU_DRIVERS, grpGpu, I18n.t(S.main_set_host_turnip),
            "Turnip / PanVK / System Vulkan",
            "host gpu driver android bionic dmabuf turnip panvk system vulkan 宿主驱动 宿主 驱动"));
        entries.add(new Entry(
            TARGET_GPU_DRIVERS, grpGpu, I18n.t(S.main_set_guest_turnip),
            "Turnip / PanVK · Nix Flake",
            "guest gpu driver linux glibc mesa turnip panvk flake 客体驱动 客体 驱动"));

        String grpComp = I18n.t(S.main_set_components);
        entries.add(new Entry(
            TARGET_USB, I18n.t(S.main_set_usb), I18n.t(S.setsec_usb_storage_title),
            I18n.t(S.setsec_usb_storage_sec),
            "/mnt/usb removable storage usb storage flash drive external ssd dolphin u盘 移动硬盘 usb存储 可移动存储 文件管理器"));
        entries.add(new Entry(
            TARGET_USB, I18n.t(S.main_set_usb), I18n.t(S.setsec_usb_sdl_hid_title),
            I18n.t(S.setsec_usb_sdl_hid_sub),
            "dualsense switch pro sdl hid hidapi libusb hid sdl_hint_hidapi_libusb gyro motion 体感 陀螺仪 直通"));
        entries.add(new Entry(
            TARGET_COMPONENTS, grpComp, I18n.t(S.setsec_comp_base_title),
            I18n.t(S.inst_manage_update_base_sub),
            "guest base runtime bases managed base rev update 客体基础环境 基础环境 底座 更新"));
        entries.add(new Entry(
            TARGET_COMPONENTS, grpComp, I18n.t(S.setsec_comp_compat_title),
            "app-recipes.json",
            "app compatibility rules recipes app-recipes.json refresh 应用兼容规则 兼容规则 兼容 配方"));
        entries.add(new Entry(
            TARGET_COMPONENTS, grpComp, I18n.t(S.setsec_cast_web_title),
            I18n.t(S.setsec_comp_cast_missing_sub),
            "aquicast web client bundle html download update Web客户端 客户端"));
        entries.add(new Entry(
            TARGET_COMPONENTS, grpComp, I18n.t(S.setsec_comp_oronix_title),
            I18n.t(S.setsec_about_update_title),
            "oronix app self update apk release version 主程序 更新 版本"));

        /* Update Settings sub-settings */
        String grpUpd = I18n.t(S.main_set_updates);
        entries.add(new Entry(
            TARGET_UPDATES, grpUpd, I18n.t(S.setsec_upd_auto_title),
            I18n.t(S.setsec_upd_wifi_title),
            "auto check updates wifi unmetered passive etag 12h skipped 自动检查更新 自动更新 检查更新 仅wifi 跳过版本"));

        /* Proxy & GitHub Acceleration sub-settings */
        String grpNet = I18n.t(S.main_set_network);
        entries.add(new Entry(
            TARGET_NETWORK, grpNet, I18n.t(S.setsec_net_sec_proxy),
            I18n.t(S.setsec_net_proxy_custom_sub),
            "http https proxy host port vpn clash system 网络与代理 代理 代理地址 端口"));
        entries.add(new Entry(
            TARGET_NETWORK, grpNet, I18n.t(S.setsec_net_sec_gh),
            I18n.t(S.setsec_net_gh_auto_sub),
            "github mirror prefix acceleration direct 镜像 前缀 加速 直连"));
        entries.add(new Entry(
            TARGET_NETWORK, grpNet, I18n.t(S.setsec_net_sec_gh_token),
            I18n.t(S.setsec_net_gh_token_custom_sub),
            "github token pat personal access token rate limit 403 api ghp 令牌 配额 限流"));

        /* Primary Mirror & Extra Caches sub-settings */
        entries.add(new Entry(
            TARGET_MIRRORS, I18n.t(S.main_set_mirrors_caches), I18n.t(S.mirror_sec_extra_caches),
            I18n.t(S.mirror_add_extra_cache_sub),
            "extra binary cache attic cachix substituter public key 额外缓存 二进制缓存 公钥"));

        /* Storage & Cache sub-settings */
        String grpStorage = I18n.t(S.main_set_storage);
        entries.add(new Entry(
            TARGET_STORAGE, grpStorage, I18n.t(S.setsec_stor_bs_title),
            I18n.t(S.setsec_stor_bs_redl),
            "bootstrap stage-0 alpine tar cache download delete 引导 缓存"));
        entries.add(new Entry(
            TARGET_STORAGE, grpStorage, I18n.t(S.setsec_stor_nix_title),
            I18n.t(S.inst_stor_private_sec),
            "shared /nix store private rootfs disk usage size 共享 存储 占用 大小"));
        entries.add(new Entry(
            TARGET_STORAGE, grpStorage, I18n.t(S.setsec_stor_gc_title),
            I18n.t(S.setsec_stor_gc_sub),
            "gc garbage collect nix-collect-garbage clean reclaim space 垃圾回收 清理 闲置 释放空间"));

        /* Backup, Restore & Sync sub-settings */
        String grpBackup = I18n.t(S.setsec_backup_title);
        entries.add(new Entry(
            TARGET_BACKUP, grpBackup, I18n.t(S.setsec_backup_export_full_title),
            I18n.t(S.setsec_backup_export_full_sub),
            "export backup json migrate 导出 备份 迁移"));
        entries.add(new Entry(
            TARGET_BACKUP, grpBackup, I18n.t(S.setsec_backup_import_file_title),
            I18n.t(S.setsec_backup_import_url_title),
            "import restore file url github json 导入 恢复 链接"));
        entries.add(new Entry(
            TARGET_BACKUP, grpBackup, I18n.t(S.setsec_backup_sec_sync),
            I18n.t(S.setsec_backup_sync_none_sub),
            "sync auto push pull saf syncthing nextcloud cloud github 同步 自动同步 推送 拉取 网盘"));

        /* Rendering & Compatibility sub-settings */
        String grpCompat = I18n.t(S.main_set_compat_render);
        entries.add(new Entry(
            TARGET_COMPAT, grpCompat, I18n.t(S.main_set_zink),
            I18n.t(S.main_set_zink_sub),
            "zink opengl gles gl kopper mesa vulkan hardware acceleration 硬件加速 垫片"));
        entries.add(new Entry(
            TARGET_COMPAT, grpCompat, I18n.t(S.main_set_vgbm),
            I18n.t(S.main_set_vgbm_sub),
            "vgbm drm gbm dmabuf chromium electron hardware compositing 硬件合成 零拷贝"));
        entries.add(new Entry(
            TARGET_COMPAT, grpCompat, I18n.t(S.main_set_glycin),
            I18n.t(S.main_set_glycin_sub),
            "glycin bwrap bubblewrap image sandbox gtk4 icon 图片 沙盒 图标"));
        entries.add(new Entry(
            TARGET_COMPAT, grpCompat, I18n.t(S.main_set_sandbox),
            I18n.t(S.main_set_sandbox_sub),
            "browser firefox electron chromium sandbox no-sandbox seccomp 浏览器 沙盒 禁用沙盒"));
        entries.add(new Entry(
            TARGET_COMPAT, grpCompat, I18n.t(S.setsec_compat_data_control_title),
            I18n.t(S.setsec_compat_data_control_sub),
            "clipboard wl-copy wl-paste data control background snoop copy paste 剪贴板 命令行 后台监听 复制 粘贴"));

        /* Audio & Microphone sub-settings */
        String grpAudio = I18n.t(S.main_set_audio);
        entries.add(new Entry(
            TARGET_AUDIO, grpAudio, I18n.t(S.main_set_audio_focus),
            I18n.t(S.setsec_audio_focus_std_sub),
            "audio focus duck mute ignore mix pulseaudio 音频焦点 压低音量 静音 混音"));
        entries.add(new Entry(
            TARGET_AUDIO, grpAudio, I18n.t(S.setsec_audio_mic_title),
            I18n.t(S.setsec_audio_mic_preset_sec),
            "mic microphone record audio input pulseaudio voice raw oronix-source 麦克风 录音 话筒 语音 采集"));

        /* Permissions & Background sub-settings */
        String grpPerm = I18n.t(S.main_set_permissions);
        entries.add(new Entry(
            TARGET_PERMISSIONS, grpPerm, I18n.t(S.main_set_all_files),
            I18n.t(S.main_set_all_files_on),
            "all files access storage permission sdcard scoped storage manage external 全部文件 存储 权限 访问"));
        if (api33Plus) {
            entries.add(new Entry(
                TARGET_PERMISSIONS, grpPerm, I18n.t(S.main_set_notif_perm),
                I18n.t(S.main_set_notif_on),
                "notification post_notifications foreground service popup permission 通知 权限 弹窗 前台服务"));
        }
        entries.add(new Entry(
            TARGET_PERMISSIONS, grpPerm, I18n.t(S.rel_set_battery_title),
            I18n.t(S.rel_set_battery_off),
            "battery optimization unrestricted background keep alive doze power saving 电池 优化 无限制 省电 防杀 后台"));
        entries.add(new Entry(
            TARGET_PERMISSIONS, grpPerm, I18n.t(S.inst_menu_shortcut_perm),
            I18n.t(S.setsec_perm_shortcut_sub),
            "shortcut desktop home screen pin icon launcher permission 快捷方式 桌面 固定 图标 权限"));

        /* Reliability sub-settings */
        String grpRel = I18n.t(S.rel_page_title);
        entries.add(new Entry(
            TARGET_RELIABILITY, grpRel, I18n.t(S.rel_diag_card_title),
            I18n.t(S.rel_sec_diagnostics),
            "diagnostics report telemetry doctor upload export sigkill 137 oom 诊断 报告 上报 脱敏 遥测"));
        entries.add(new Entry(
            TARGET_RELIABILITY, grpRel, I18n.t(S.rel_wakelock_title),
            I18n.t(S.rel_wakelock_sub_off),
            "wakelock keep cpu awake screen off background sleep 唤醒锁 息屏 后台"));

        /* About sub-settings */
        String grpAbout = I18n.t(S.main_set_about);
        entries.add(new Entry(
            TARGET_ABOUT, grpAbout, I18n.t(S.setsec_about_sec_env),
            I18n.t(S.main_set_host_kernel) + " \u00b7 " + I18n.t(S.setsec_about_pid) + " \u00b7 " + I18n.t(S.main_set_gfx_runtime),
            "host kernel uname api pid service process janux graphics runtime abi arm64 宿主内核 服务进程 图形与运行时"));
        entries.add(new Entry(
            TARGET_ABOUT, grpAbout, I18n.t(S.setsec_about_gh),
            I18n.t(S.setsec_about_tg) + " \u00b7 " + I18n.t(S.setsec_about_sponsor),
            "github repository open source telegram channel sponsor donate release feedback 开源 仓库 开源仓库 频道 赞助 打赏"));

        return Collections.unmodifiableList(entries);
    }
}

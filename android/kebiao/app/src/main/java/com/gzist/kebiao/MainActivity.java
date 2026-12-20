package com.gzist.kebiao;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.NotificationManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Canvas;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.InputType;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.text.style.StyleSpan;
import android.util.Base64;
import android.view.ActionMode;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.Menu;
import android.view.MenuItem;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.HorizontalScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 课表主界面 — 纯代码构建 UI，WakeUp课程表风格网格
 * 首次打开：手动输入学号密码；之后保存本地，打开自动登录显示本周课表
 */
public class MainActivity extends Activity implements KbEngine.Callback {

    private static final String PREFS = Str.prefs();
    // 自动刷新节流：距上次成功拉取不足此间隔时，打开 App 直接用缓存不再请求教务
    // （课表一天内基本不变，避免大量用户同时打开打崩教务）
    private static final long AUTO_REFRESH_INTERVAL_MS = 24L * 60 * 60 * 1000;

    // WakeUp 风格卡片配色由 Theme.palette() 提供（浅色/深色两套）
    // 各节次起止时间（与闹钟排定共用同一份定义）
    private static final String[] PERIOD_START = Reminders.PERIOD_START;
    private static final String[] PERIOD_END = Reminders.PERIOD_END;
    private static final String[] DAY_CH = {"", "一", "二", "三", "四", "五", "六", "日"};
    private static final int N_PERIOD = Reminders.N_PERIOD;
    /** 周次上限由教务自动匹配的整学期课程周次决定，按课表档案持久化；未同步前按学期起始日推算 */
    private int maxWeek() {
        int w = prefs.getInt("week_limit_" + pid(), 0);
        if (w <= 0) w = limitFromTermCache();
        return w > 0 ? w : Math.max(1, KbEngine.currentWeek());
    }

    /** 整学期课程 zcd 里出现过的最大周（zcd 解析上限 30），解析不出返回 0 */
    private int termMaxWeek(List<KbEngine.Course> courses) {
        int max = 0;
        if (courses == null) return 0;
        for (KbEngine.Course c : courses) {
            java.util.TreeSet<Integer> ws = KbEngine.weeksOf(c.zcd);
            if (!ws.isEmpty() && ws.last() > max) max = ws.last();
        }
        return Math.min(max, 30);
    }

    /** 从本地 term_<档案> 缓存推导上限并落盘；旧版按当前周锁定的 max_week_ 不再作为依据 */
    private int limitFromTermCache() {
        String term = prefs.getString("term_" + pid(), "");
        if (term.isEmpty()) return 0;
        try {
            int w = termMaxWeek(KbEngine.fromJson(new JSONObject(term)).courses);
            if (w > 0) prefs.edit().putInt("week_limit_" + pid(), w).apply();
            return w;
        } catch (Exception ignored) {
            return 0;
        }
    }

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    /**
     * 后台任务池：登录轮询最长会占线程 300 秒，若用单线程，
     * 期间点「同步课表」只会排队（表现为点了没反应 / 一直转圈），因此不能是单线程。
     */
    private final ExecutorService executor = Executors.newFixedThreadPool(3);

    private SharedPreferences prefs;
    private KbEngine engine;
    private int showWeek = 0;      // 当前显示的周次
    private int homeWeek = 0;      // 按学期起始日 + 今天自动匹配的本周（提醒只对齐这一周）
    private KbEngine.ScheduleResult lastKb = null;   // 最近一次渲染的课表（供开关重排闹钟）
    /** 长按图标快捷方式待执行的动作（课表加载完成后触发） */
    /** 长按图标快捷方式待执行动作 */
    private String pendingShortcut;
    /** 从桌面组件点进来时待展开的单日视图 */
    private boolean pendingDayView;
    private boolean weekLoading = false;
    private ScrollView sv;
    private float downY;
    private boolean pullArmed;
    private long lastPullRefreshMs;   // 下拉刷新冷却，防连点

    private TextView tvStatus;
    private TextView tvAccount;
    private LinearLayout loginPanel, schedulePanel;
    private TextView tvLoginHint;
    private ImageView ivQr;
    private Button btnLogin, btnShareQr, btnSaveQr;
    /** 当前二维码对应的登录链接与 PNG（同一台手机上分享/存图用） */
    private String qrShareUrl = "";
    private byte[] qrPngBytes;
    /** 正在等待扫码：避免重复点击叠加多个登录流程 */
    private boolean qrLoading = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (!checkSignature()) {
            Toast.makeText(this, "签名校验失败，请从官方渠道获取", Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        CrashGuard.install(this);
        prefs = getSharedPreferences(PREFS, 0);
        pendingShortcut = shortcutOf(getIntent());
        pendingDayView = getIntent() != null && getIntent().getBooleanExtra("open_day", false);
        CrashGuard.noticeIfRecovered(this);
        KbEngine.loadSemStart(this);   // 加载本地缓存的学期起始日（首次用兜底值）
        Theme.init(this);
        applySystemBars();
        engine = new KbEngine(this);
        buildUi();
        initGesture();
        autoStart();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        // 后台任务持有 Activity，销毁时必须关闭线程池
        executor.shutdownNow();
        qrLoading = false;
    }

    /** 长按图标的静态快捷方式：只认本应用自定义 action，取 jump_target */
    private static String shortcutOf(Intent i) {
        if (i == null || !"com.gzist.kebiao.SHORTCUT".equals(i.getAction())) return null;
        return i.getStringExtra("jump_target");
    }

    /** 课表数据就绪后执行快捷方式动作（未登录时会等到登录完成再执行） */
    private void runShortcut() {
        String s = pendingShortcut;
        pendingShortcut = null;
        if (s == null) return;
        if ("share".equals(s)) showShareDialog();
        else if ("data".equals(s)) showDataDialog();
        else if ("code".equals(s)) showCodeDialog();
    }

    /** 状态栏/导航栏跟随深浅色（深色用浅色文字，浅色用深色文字） */
    private void applySystemBars() {
        try {
            getWindow().setStatusBarColor(Theme.bg());
            getWindow().setNavigationBarColor(Theme.bg());
            View dv = getWindow().getDecorView();
            int flags = dv.getSystemUiVisibility();
            if (Theme.isDark()) {
                flags &= ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                flags &= ~View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            } else {
                flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                flags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            }
            dv.setSystemUiVisibility(flags);
        } catch (Exception ignored) {
        }
    }

    /** 签名校验：比对当前 APK 的证书 SHA-256，防二次打包冒名分发 */
    private boolean checkSignature() {
        try {
            android.content.pm.PackageInfo pi = getPackageManager().getPackageInfo(
                    getPackageName(), PackageManager.GET_SIGNATURES);
            if (pi.signatures == null || pi.signatures.length == 0) return false;
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(pi.signatures[0].toByteArray());
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < digest.length; i++) {
                if (i > 0) sb.append(':');
                sb.append(String.format("%02X", digest[i]));
            }
            return sb.toString().equals(Str.sig());
        } catch (Exception e) {
            return false;
        }
    }

    // ==================== 左右滑动切周（跟手 + 边界阻尼 + 进场动画） ====================

    private VelocityTracker vt;
    private boolean hClaimed;       // 本次手势已判定为横向切周
    private float hDownX, hDownY;
    private int slideInDir;         // 新一周渲染后的进场方向：+1 从右进，-1 从左进
    private boolean weekAnimating;  // 动画期间忽略新手势，避免连滑错位
    private View weekStrip;         // 周次条：它自己需要横向滚动，不参与切周手势
    private boolean downInStrip;

    private void initGesture() {
        // 手势改为在 dispatchTouchEvent 里跟手处理，见 canSwitchWeek / commitWeekSwitch
    }

    /** 当前是否允许左右切周（有课表、没在加载、没在动画） */
    private boolean canSwitchWeek() {
        return !weekAnimating && !weekLoading && showWeek > 0
                && schedulePanel.getVisibility() == View.VISIBLE;
    }

    /** 触点是否落在周次条上（屏幕坐标换算，避免嵌套层级算错） */
    private boolean hitWeekStrip(MotionEvent ev) {
        View s = weekStrip;
        if (s == null || s.getVisibility() != View.VISIBLE) return false;
        int[] sLoc = new int[2];
        int[] wLoc = new int[2];
        s.getLocationOnScreen(sLoc);
        getWindow().getDecorView().getLocationOnScreen(wLoc);
        float left = sLoc[0] - wLoc[0];
        float top = sLoc[1] - wLoc[1];
        return ev.getX() >= left && ev.getX() <= left + s.getWidth()
                && ev.getY() >= top && ev.getY() <= top + s.getHeight();
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                if (vt != null) vt.recycle();
                vt = VelocityTracker.obtain();
                vt.addMovement(ev);
                hDownX = ev.getX();
                hDownY = ev.getY();
                hClaimed = false;
                downInStrip = hitWeekStrip(ev);
                downY = ev.getY();
                pullArmed = sv != null && sv.getScrollY() == 0 && canSwitchWeek();
                break;

            case MotionEvent.ACTION_MOVE:
                if (vt != null) vt.addMovement(ev);
                float dx = ev.getX() - hDownX;
                float dy = ev.getY() - hDownY;
                if (!hClaimed && !downInStrip && canSwitchWeek()
                        && Math.abs(dx) > dp(10) && Math.abs(dx) > Math.abs(dy) * 1.25f) {
                    hClaimed = true;
                    pullArmed = false;
                    cancelChildTouch(ev);   // 让课程卡片收到 CANCEL，不会被误判成点击
                }
                if (hClaimed) {
                    // 边界阻尼：第 1 周再右滑 / 最后一周再左滑，只跟手一小段
                    float shift = dx;
                    if ((showWeek <= 1 && dx > 0) || (showWeek >= maxWeek() && dx < 0)) shift = dx * 0.32f;
                    schedulePanel.setTranslationX(shift);
                    return true;
                }
                // 下拉刷新: 仅当课表可见且已滚动到顶部
                if (pullArmed && dy > dp(80)) {
                    pullArmed = false;
                    long now = System.currentTimeMillis();
                    if (now - lastPullRefreshMs < 5000) {
                        // 5 秒冷却，防连点打崩教务：明确提示，避免用户以为没点动而继续狂点
                        Toast.makeText(this, "刷新太快了，请 5 秒后再试（避免教务账号被锁）",
                                Toast.LENGTH_SHORT).show();
                        break;
                    }
                    lastPullRefreshMs = now;
                    tvStatus.setText("正在刷新...");
                    loadWeek(showWeek, true);
                }
                break;

            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                if (vt != null) {
                    vt.addMovement(ev);
                    vt.computeCurrentVelocity(1000);
                }
                if (hClaimed) {
                    float dx2 = ev.getX() - hDownX;
                    float vx = vt == null ? 0 : vt.getXVelocity();
                    hClaimed = false;
                    boolean forward = dx2 < 0;                 // 左滑 = 下一周
                    int target = showWeek + (forward ? 1 : -1);
                    float w = Math.max(schedulePanel.getWidth(), dp(120));
                    boolean far = Math.abs(dx2) > w * 0.24f;
                    boolean fast = Math.abs(vx) > dp(650);
                    if ((far || fast) && target >= 1 && target <= maxWeek()) {
                        commitWeekSwitch(target, forward);
                    } else {
                        if ((far || fast) && (target < 1 || target > maxWeek())) {
                            Toast.makeText(this,
                                    target < 1 ? "已经是第 1 周" : "已经是第 " + maxWeek() + " 周",
                                    Toast.LENGTH_SHORT).show();
                        }
                        springBack();
                    }
                    if (vt != null) {
                        vt.recycle();
                        vt = null;
                    }
                    return true;
                }
                if (vt != null) {
                    vt.recycle();
                    vt = null;
                }
                break;
        }
        return super.dispatchTouchEvent(ev);
    }

    /** 给子 View 补一个 CANCEL，避免滑动过程中卡片一直处于按压态或被当成点击 */
    private void cancelChildTouch(MotionEvent ev) {
        MotionEvent cancel = MotionEvent.obtain(ev);
        cancel.setAction(MotionEvent.ACTION_CANCEL);
        super.dispatchTouchEvent(cancel);
        cancel.recycle();
    }

    /** 松手回弹（未达到切周阈值） */
    private void springBack() {
        schedulePanel.animate().translationX(0).setDuration(160).start();
    }

    /** 确认切周：记下进场方向，交给渲染阶段做滑入动画 */
    private void commitWeekSwitch(int target, boolean forward) {
        slideInDir = forward ? 1 : -1;
        schedulePanel.setTranslationX(0);
        schedulePanel.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
        loadWeek(target, false);
    }

    /** 新课表渲染后的滑入 + 淡入（只在手势切周时触发，点周次条不播） */
    private void playWeekEnter() {
        int dir = slideInDir;
        slideInDir = 0;
        schedulePanel.setTranslationX(0);
        schedulePanel.setAlpha(1f);
        if (dir == 0 || !animatorEnabled()) return;
        float w = Math.max(schedulePanel.getWidth(), dp(160));
        weekAnimating = true;
        schedulePanel.setTranslationX(dir > 0 ? w * 0.28f : -w * 0.28f);
        schedulePanel.setAlpha(0.25f);
        schedulePanel.animate().translationX(0).alpha(1f).setDuration(190)
                .withEndAction(() -> weekAnimating = false).start();
    }

    /** 尊重系统「动画程序时长缩放 = 关闭」：关闭后不做切页/回弹动画 */
    private boolean animatorEnabled() {
        try {
            return Settings.Global.getFloat(getContentResolver(),
                    Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f;
        } catch (Exception e) {
            return true;
        }
    }

    /**
     * 显示指定周。force=false：只读该周缓存，没有缓存就显示「待同步」占位，绝不联网；
     * force=true：用户主动同步（下拉刷新 / 同步按钮）时才请求教务。
     */
    private void loadWeek(int week, boolean force) {
        if (weekLoading || week < 1 || week > maxWeek()) return;
        final String id = pid();
        if (!force) {
            String cache = prefs.getString("cache_" + id + "_" + week, "");
            if (!cache.isEmpty()) {
                try {
                    JSONObject cj = new JSONObject(cache);
                    KbEngine.ScheduleResult cr = KbEngine.fromJson(cj.getJSONObject("data"));
                    showSchedule(cr);
                    String time = cj.optString("time", "");
                    tvStatus.setText("第" + week + "周 · 缓存" + (time.isEmpty() ? "" : " " + time));
                    return;
                } catch (Exception ignored) {
                }
            }
            showWeekPlaceholder(week);
            return;
        }
        weekLoading = true;
        tvStatus.setText("正在同步第" + week + "周...");
        executor.execute(() -> {
            // 网络抖动时先重试一次，避免把「一次请求失败」误判成会话失效而多走一次登录
            KbEngine.ScheduleResult res = null;
            for (int attempt = 0; attempt < 2 && res == null; attempt++) {
                try {
                    res = engine.fetchKb(week);
                } catch (Exception e) {
                    if (attempt == 0) {
                        try {
                            Thread.sleep(700);
                        } catch (InterruptedException ignored) {
                        }
                    }
                }
            }
            final KbEngine.ScheduleResult ok = res;
            mainHandler.post(() -> {
                weekLoading = false;
                if (ok != null) {
                    String user = pidUser(id);
                    if (!user.isEmpty()) {
                        try {
                            saveAccount(user, "", new JSONObject(engine.getJwCookies()).toString());
                        } catch (Exception ignored) {
                        }
                    }
                    showSchedule(ok);
                } else {
                    // 会话失效：先静默续期（不扫码），续不上才回到扫码页
                    slideInDir = 0;
                    schedulePanel.setTranslationX(0);
                    schedulePanel.setAlpha(1f);
                    tvStatus.setText("会话失效，正在复用登录...");
                    silentRelogin(pidUser(id));
                }
            });
        });
    }

    /** 该周没有本地缓存：只提示手动同步，不自动请求教务 */
    private void showWeekPlaceholder(final int week) {
        schedulePanel.removeAllViews();
        schedulePanel.setVisibility(View.VISIBLE);
        loginPanel.setVisibility(View.GONE);

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        box.setPadding(dp(24), dp(56), dp(24), dp(16));

        TextView title = new TextView(this);
        title.setText("第" + week + "周还没有缓存");
        title.setTextSize(17);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(Theme.text());
        box.addView(title);

        TextView desc = new TextView(this);
        desc.setText("\n课表不会自动更新。需要这一周的数据时，点下面按钮手动同步。");
        desc.setTextSize(13);
        desc.setTextColor(Theme.sub());
        desc.setGravity(Gravity.CENTER);
        desc.setLineSpacing(dp(4), 1f);
        box.addView(desc);

        Button sync = new Button(this);
        sync.setText("同步第 " + week + " 周");
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(18);
        box.addView(sync, lp);
        sync.setOnClickListener(v -> loadWeek(week, true));

        schedulePanel.addView(box);
        tvStatus.setText("第" + week + "周 · 未同步");
    }

    // ==================== UI 构建 ====================

    private int dp(float v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private void buildUi() {
        sv = new ScrollView(this);
        sv.setFillViewport(true);
        sv.setBackgroundColor(Theme.bg());
        // targetSdk 36 起系统强制边到边，自行给内容加上系统栏高度，避免顶到状态栏下面
        sv.setOnApplyWindowInsetsListener((v, insets) -> {
            int top;
            int bottom;
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets bars =
                        insets.getInsets(android.view.WindowInsets.Type.systemBars());
                top = bars.top;
                bottom = bars.bottom;
            } else {
                top = insets.getSystemWindowInsetTop();
                bottom = insets.getSystemWindowInsetBottom();
            }
            v.setPadding(0, top, 0, bottom);
            return insets;
        });
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(10);
        root.setPadding(pad, pad, pad, pad);
        root.setBackgroundColor(Theme.bg());

        // 顶部行：状态 + 切换账号
        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(0, 0, 0, dp(6));
        tvStatus = new TextView(this);
        tvStatus.setTextSize(13);
        tvStatus.setTextColor(Theme.faint());
        tvStatus.setSingleLine(true);
        tvStatus.setEllipsize(android.text.TextUtils.TruncateAt.END);
        topBar.addView(tvStatus, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        // 当前登录账号（登录后显示）
        tvAccount = new TextView(this);
        tvAccount.setTextSize(12);
        tvAccount.setTextColor(Theme.timeText());
        tvAccount.setSingleLine(true);
        tvAccount.setEllipsize(android.text.TextUtils.TruncateAt.END);
        tvAccount.setMaxWidth(dp(120));   // 给状态栏留足空间，避免缓存时间被挤断
        tvAccount.setVisibility(View.GONE);
        tvAccount.setPadding(dp(4), dp(4), dp(8), dp(4));
        tvAccount.setMinimumHeight(dp(48));
        tvAccount.setGravity(Gravity.CENTER_VERTICAL);
        ripple(tvAccount);
        tvAccount.setOnClickListener(v -> switchAccount());
        LinearLayout.LayoutParams lpAcc = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lpAcc.rightMargin = dp(8);
        topBar.addView(tvAccount, lpAcc);
        TextView tvFunc = new TextView(this);
        tvFunc.setText("功能");
        tvFunc.setTextSize(13);
        tvFunc.setTextColor(Theme.accent());
        tvFunc.setPadding(dp(10), dp(4), dp(2), dp(4));
        tvFunc.setMinimumHeight(dp(48));
        tvFunc.setGravity(Gravity.CENTER_VERTICAL);
        ripple(tvFunc);
        tvFunc.setOnClickListener(v -> showFeatureDialog());
        topBar.addView(tvFunc);
        root.addView(topBar);

        // 登录面板：企业微信扫码（2026-12 CAS 升级后账密必触发短信，旧验证码登录已废弃）
        loginPanel = new LinearLayout(this);
        loginPanel.setOrientation(LinearLayout.VERTICAL);
        loginPanel.setGravity(Gravity.CENTER_HORIZONTAL);
        loginPanel.setVisibility(View.GONE);
        tvLoginHint = new TextView(this);
        tvLoginHint.setTextSize(14);
        tvLoginHint.setTextColor(Theme.text());
        tvLoginHint.setGravity(Gravity.CENTER);
        tvLoginHint.setText("请用手机企业微信扫描二维码登录");
        tvLoginHint.setPadding(0, dp(8), 0, dp(12));
        loginPanel.addView(tvLoginHint);
        ivQr = new ImageView(this);
        ivQr.setScaleType(ImageView.ScaleType.FIT_CENTER);
        ivQr.setAdjustViewBounds(true);
        ivQr.setContentDescription("登录二维码，点击放大");
        ripple(ivQr);
        ivQr.setOnClickListener(v -> showQrZoom());
        loginPanel.addView(ivQr, new LinearLayout.LayoutParams(dp(240), dp(240)));
        // 同一台手机登录：二维码在手机屏上，需要发到企业微信里点开，或存相册后用「扫一扫→相册」
        LinearLayout qrBtns = new LinearLayout(this);
        qrBtns.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams lpRow = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lpRow.topMargin = dp(14);
        btnSaveQr = new Button(this);
        btnSaveQr.setText("保存图片");
        btnSaveQr.setEnabled(false);
        qrBtns.addView(btnSaveQr, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        btnShareQr = new Button(this);
        btnShareQr.setText("发链接");
        btnShareQr.setEnabled(false);
        LinearLayout.LayoutParams lpHalf = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1);
        lpHalf.leftMargin = dp(6);
        qrBtns.addView(btnShareQr, lpHalf);
        loginPanel.addView(qrBtns, lpRow);
        btnLogin = new Button(this);
        btnLogin.setText("重新生成二维码");
        LinearLayout.LayoutParams lpBtn = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lpBtn.topMargin = dp(6);
        loginPanel.addView(btnLogin, lpBtn);
        root.addView(loginPanel);

        // 课表面板
        schedulePanel = new LinearLayout(this);
        schedulePanel.setOrientation(LinearLayout.VERTICAL);
        schedulePanel.setVisibility(View.GONE);
        root.addView(schedulePanel);

        sv.addView(root);
        setContentView(sv);

        btnLogin.setOnClickListener(v -> regenQr());
        btnShareQr.setOnClickListener(v -> shareQrLink());
        btnSaveQr.setOnClickListener(v -> saveQrImage());
    }

    /** 把二维码对应的登录链接发到企业微信里点开（同一台手机的唯一免扫码路径） */
    private void shareQrLink() {
        String url = qrShareUrl;
        if (url == null || url.isEmpty()) {
            Toast.makeText(this, "二维码还没生成好，请稍等", Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            // 优先直接在企业微信里打开（同一台手机最省事），失败再走系统分享
            Intent view = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            view.setPackage("com.tencent.wxwork");
            startActivity(view);
            return;
        } catch (Exception ignored) {
        }
        try {
            Intent i = new Intent(Intent.ACTION_SEND);
            i.setType("text/plain");
            i.putExtra(Intent.EXTRA_SUBJECT, "课表登录");
            i.putExtra(Intent.EXTRA_TEXT,
                    "课表登录：在手机企业微信里打开下面的链接即可完成登录（300 秒内有效）\n" + url);
            startActivity(Intent.createChooser(i, "发送到企业微信"));
        } catch (Exception e) {
            copyText(url);
            Toast.makeText(this, "已复制登录链接，可粘贴到企业微信里打开", Toast.LENGTH_LONG).show();
        }
    }

    /** 保存二维码到相册：企业微信「扫一扫 → 相册」里选这张即可 */
    private void saveQrImage() {
        final byte[] png = qrPngBytes;
        if (png == null) {
            Toast.makeText(this, "二维码还没生成好，请稍等", Toast.LENGTH_SHORT).show();
            return;
        }
        if (Build.VERSION.SDK_INT < 29) {
            Toast.makeText(this, "系统版本过低，请用「发到企业微信」", Toast.LENGTH_LONG).show();
            return;
        }
        try {
            ContentValues cv = new ContentValues();
            cv.put(android.provider.MediaStore.Images.Media.DISPLAY_NAME,
                    "kebiao_qr_" + System.currentTimeMillis() + ".png");
            cv.put(android.provider.MediaStore.Images.Media.MIME_TYPE, "image/png");
            cv.put(android.provider.MediaStore.Images.Media.RELATIVE_PATH,
                    android.os.Environment.DIRECTORY_PICTURES + "/课表");
            Uri uri = getContentResolver().insert(
                    android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv);
            if (uri == null) throw new Exception("相册不可写");
            OutputStream os = getContentResolver().openOutputStream(uri);
            if (os == null) throw new Exception("打开相册文件失败");
            try {
                os.write(png);
            } finally {
                os.close();
            }
            Toast.makeText(this, "已保存到相册：企业微信「扫一扫 → 相册」里选它",
                    Toast.LENGTH_LONG).show();
        } catch (Exception e) {
            Toast.makeText(this, "保存失败：" + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    /** 开始扫码登录（后台线程跑协议；已在等待时忽略重复点击） */
    /** 登录页底部挂一块实时日志，出问题直接截图发回来就能定位 */
    private TextView tvDiag;

    private void ensureDiagView() {
        if (tvDiag != null || loginPanel == null) return;
        tvDiag = new TextView(this);
        tvDiag.setTextSize(10f);
        tvDiag.setTypeface(Typeface.MONOSPACE);
        tvDiag.setTextColor(Theme.sub());
        tvDiag.setTextIsSelectable(true);
        tvDiag.setPadding(dp(10), dp(6), dp(10), dp(6));
        tvDiag.setText(Diag.dump());

        ScrollView sc = new ScrollView(this);
        sc.addView(tvDiag);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(170));
        lp.topMargin = dp(10);
        sc.setLayoutParams(lp);
        loginPanel.addView(sc);

        Diag.setListener(all -> mainHandler.post(() -> {
            if (tvDiag == null) return;
            tvDiag.setText(all);
            if (tvDiag.getParent() instanceof ScrollView) {
                ((ScrollView) tvDiag.getParent()).fullScroll(View.FOCUS_DOWN);
            }
        }));
    }

    private void showDiagDialog() {
        TextView t = new TextView(this);
        t.setTextSize(10f);
        t.setTypeface(Typeface.MONOSPACE);
        t.setTextIsSelectable(true);
        t.setPadding(dp(12), dp(8), dp(12), dp(8));
        String all = Diag.dump();
        t.setText(all.isEmpty() ? "还没有日志，先发起一次登录" : all);
        ScrollView sc = new ScrollView(this);
        sc.addView(t);
        new AlertDialog.Builder(this, Theme.dialogStyle())
                .setTitle("登录诊断日志")
                .setView(sc)
                .setPositiveButton("复制", (d, w) -> copyText(Diag.dump()))
                .setNeutralButton("清空", (d, w) -> Diag.clear())
                .setNegativeButton("关闭", null)
                .show();
    }

    /** 手动指定上报给服务端的公网出口 IP（自动取不到时使用） */
    private void editClientIp() {
        EditText et = new EditText(this);
        et.setText(prefs.getString("manual_ip", ""));
        et.setHint("留空 = 自动获取，例如 1.2.3.4");
        et.setInputType(InputType.TYPE_CLASS_TEXT);
        et.setSingleLine(true);
        new AlertDialog.Builder(this, Theme.dialogStyle())
                .setTitle("客户端公网 IP")
                .setMessage("服务端需要客户端的公网出口 IP。\n"
                        + "填手机当前的公网出口 IP（浏览器搜「IP」即可看到），填错会导致请求失败。")
                .setView(et)
                .setPositiveButton("保存并重新出码", (d, w) -> {
                    String ip = et.getText().toString().trim();
                    prefs.edit().putString("manual_ip", ip).apply();
                    QrLogin.setManualIp(ip);
                    regenQr();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void startQrLogin() {
        if (qrLoading) return;
        qrLoading = true;
        ensureDiagView();
        Diag.log("—— 重新出码 ——");
        loginPanel.setVisibility(View.VISIBLE);
        schedulePanel.setVisibility(View.GONE);
        btnLogin.setEnabled(false);
        btnShareQr.setEnabled(false);
        btnSaveQr.setEnabled(false);
        qrShareUrl = "";
        qrPngBytes = null;
        ivQr.setImageDrawable(null);
        tvLoginHint.setText("正在获取登录二维码...");
        tvStatus.setText("正在获取登录二维码...");
        // 任何进入扫码页的路径都隐藏顶栏账号入口，避免旧账号按钮残留在登录页
        tvAccount.setVisibility(View.GONE);
        // 微信 / 企业微信扫码服务端等价，由服务端自行确认；客户端不再提供切换，固定企业微信即可
        QrLogin.setPlatform("weChatCp");
        QrLogin.setManualIp(prefs.getString("manual_ip", ""));
        QrLogin.setClientIp(prefs.getString("client_ip", ""));
        executor.execute(() -> engine.qrLogin());
    }

    /** 放弃当前二维码，重新出一张（旧链接/图片一并作废） */
    private void regenQr() {
        engine.cancelQrLogin();
        qrLoading = false;
        startQrLogin();
    }

    /** 点击二维码弹出大图，方便另一台设备对准扫描 */
    private void showQrZoom() {
        if (ivQr.getDrawable() == null) return;
        ImageView big = new ImageView(this);
        big.setScaleType(ImageView.ScaleType.FIT_CENTER);
        big.setAdjustViewBounds(true);
        big.setImageDrawable(ivQr.getDrawable());
        big.setPadding(dp(16), dp(16), dp(16), dp(16));
        new AlertDialog.Builder(this, Theme.dialogStyle())
                .setTitle("用手机企业微信扫码登录")
                .setView(big)
                .setPositiveButton("关闭", null)
                .show();
    }

    // ==================== 多账号存储 ====================
    // prefs["accounts"] = [{"u":"学号","p":"密码","cookies":"{...}"}], prefs["active_user"] = 当前账号

    private JSONArray getAccounts() {
        try {
            return new JSONArray(prefs.getString("accounts", "[]"));
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    private JSONObject findAccount(String u) {
        JSONArray arr = getAccounts();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject a = arr.optJSONObject(i);
            if (a != null && u.equals(a.optString("u"))) return a;
        }
        return null;
    }

    // ==================== 多课表（WakeUp 式课表档案） ====================
    // prefs["profiles"] = [{"id":"档案ID","u":"学号","n":"课表名"}]
    // 一份档案 = 一份独立课表（独立缓存、独立周次、独立课程），同一学号可以有多份

    private JSONArray getProfiles() {
        try {
            return new JSONArray(prefs.getString("profiles", "[]"));
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    private void saveProfiles(JSONArray arr) {
        prefs.edit().putString("profiles", arr.toString()).apply();
    }

    private JSONObject findProfile(String id) {
        JSONArray arr = getProfiles();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject p = arr.optJSONObject(i);
            if (p != null && id.equals(p.optString("id"))) return p;
        }
        return null;
    }

    /** 当前档案 ID；老数据没有 profiles 时退化为学号，保证缓存键不变 */
    private String pid() {
        String id = prefs.getString("active_profile", "");
        if (!id.isEmpty() && findProfile(id) != null) return id;
        return prefs.getString("active_user", "");
    }

    /** 档案所属学号 */
    private String pidUser(String id) {
        JSONObject p = findProfile(id);
        String u = p == null ? "" : p.optString("u");
        return u.isEmpty() ? id : u;
    }

    /** 档案显示名（没起名就用「学号 的课表」） */
    private String pname(String id) {
        JSONObject p = findProfile(id);
        String n = p == null ? "" : p.optString("n");
        if (!n.isEmpty()) return n;
        String u = pidUser(id);
        return u.isEmpty() ? "课表" : aliasOf(u) + " 的课表";
    }

    /** 为已存账号补齐默认档案（幂等，每次启动跑） */
    private void migrateProfiles() {
        JSONArray arr = getProfiles();
        JSONArray accs = getAccounts();
        boolean dirty = false;
        for (int i = 0; i < accs.length(); i++) {
            JSONObject a = accs.optJSONObject(i);
            String u = a == null ? "" : a.optString("u");
            if (u.isEmpty()) continue;
            if (findProfile(u) == null) {
                try {
                    JSONObject p = new JSONObject();
                    p.put("id", u);
                    p.put("u", u);
                    p.put("n", "");
                    arr.put(p);
                    dirty = true;
                } catch (Exception ignored) {
                }
            }
        }
        if (dirty) saveProfiles(arr);
        String active = prefs.getString("active_profile", "");
        if (active.isEmpty() || findProfile(active) == null) {
            String u = prefs.getString("active_user", "");
            prefs.edit().putString("active_profile", u).apply();
        }
    }

    /** 当前账号下新建一份空课表，返回新档案 ID */
    private String createProfile(String user, String name) {
        String id = user + "#" + System.currentTimeMillis();
        try {
            JSONArray arr = getProfiles();
            JSONObject p = new JSONObject();
            p.put("id", id);
            p.put("u", user);
            p.put("n", name == null ? "" : name);
            arr.put(p);
            saveProfiles(arr);
        } catch (Exception ignored) {
        }
        return id;
    }

    /** 切换课表：只换档案，不重登、不联网 */
    private void switchProfile(String id) {
        if (id.equals(pid())) return;
        Reminders.clearScheduleState(this);
        weekLoading = false;      // 上一份课表可能还有任务在跑，别把新一轮同步卡住
        prefs.edit().putString("active_profile", id)
                .putString("active_user", pidUser(id)).apply();
        homeWeek = prefs.getInt("home_week_" + id, 0);
        showWeek = 0;
        schedulePanel.removeAllViews();
        schedulePanel.setVisibility(View.GONE);
        autoStart();
    }

    /** 删除课表档案及其全部缓存 */
    private void deleteProfile(String id) {
        try {
            final String owner = pidUser(id);   // 必须在移除档案前取，否则退化成档案 ID
            final boolean wasActive = id.equals(pid());
            JSONArray arr = getProfiles();
            JSONArray keep = new JSONArray();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject p = arr.optJSONObject(i);
                if (p != null && id.equals(p.optString("id"))) continue;
                if (p != null) keep.put(p);
            }
            saveProfiles(keep);
            SharedPreferences.Editor e = prefs.edit()
                    .remove("cache_" + id).remove("last_fetch_" + id)
                    .remove("term_" + id).remove("home_week_" + id)
                    .remove("week_limit_" + id).remove("max_week_" + id);
            for (String k : prefs.getAll().keySet()) {
                if (k.startsWith("cache_" + id + "_") || k.startsWith("last_fetch_" + id + "_")) {
                    e.remove(k);
                }
            }
            e.apply();
            if (wasActive) {
                // 优先切到同账号剩下的课表，避免停在空白态
                String next = "";
                for (int i = 0; i < keep.length(); i++) {
                    JSONObject p = keep.optJSONObject(i);
                    if (p != null && owner.equals(p.optString("u"))) {
                        next = p.optString("id");
                        break;
                    }
                }
                if (!next.isEmpty()) {
                    prefs.edit().putString("active_profile", next).apply();
                } else {
                    prefs.edit().remove("active_profile").apply();
                    Reminders.clearScheduleState(this);
                    schedulePanel.removeAllViews();
                    schedulePanel.setVisibility(View.GONE);
                    homeWeek = 0;
                    showWeek = 0;
                }
                autoStart();
            }
        } catch (Exception ignored) {
        }
    }

    /** 新增或更新某个账号（只动自己的槽位，不影响其他账号）；密码/会话加密落盘 */
    private void saveAccount(String u, String p, String cookiesJson) {
        try {
            JSONArray arr = getAccounts();
            boolean found = false;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject a = arr.getJSONObject(i);
                if (u.equals(a.optString("u"))) {
                    a.put("p", KeystoreHelper.encrypt(p));
                    a.put("cookies", KeystoreHelper.encrypt(cookiesJson));
                    found = true;
                    break;
                }
            }
            if (!found) {
                JSONObject a = new JSONObject();
                a.put("u", u);
                a.put("p", KeystoreHelper.encrypt(p));
                a.put("cookies", KeystoreHelper.encrypt(cookiesJson));
                arr.put(a);
            }
            prefs.edit().putString("accounts", arr.toString()).apply();
        } catch (Exception ignored) {
        }
    }

    /** 已存的明文密码/会话统一迁移为密文（幂等，可每次启动跑） */
    private void migratePlaintext() {
        try {
            JSONArray arr = getAccounts();
            boolean dirty = false;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject a = arr.getJSONObject(i);
                String p = a.optString("p"), ck = a.optString("cookies");
                if (!p.isEmpty() && !KeystoreHelper.isEncrypted(p)) {
                    a.put("p", KeystoreHelper.encrypt(p));
                    dirty = true;
                }
                if (!ck.isEmpty() && !KeystoreHelper.isEncrypted(ck)) {
                    a.put("cookies", KeystoreHelper.encrypt(ck));
                    dirty = true;
                }
            }
            if (dirty) prefs.edit().putString("accounts", arr.toString()).apply();
        } catch (Exception ignored) {
        }
    }

    /** 清空当前账号的会话（触发重新登录） */
    private void clearActiveCookies() {
        JSONObject a = findAccount(prefs.getString("active_user", ""));
        if (a != null) saveAccount(a.optString("u"), a.optString("p"), "");
    }

    /** 保存统一认证会话（加密）：教务会话失效时用它静默续期，免重复扫码 */
    private void saveCasSession(String user) {
        try {
            Map<String, String> cas = engine.getCasCookies();
            if (user == null || user.isEmpty() || cas.isEmpty()) return;
            prefs.edit().putString("cas_" + user,
                    KeystoreHelper.encrypt(new JSONObject(cas).toString())).apply();
        } catch (Exception ignored) {
        }
    }

    /**
     * 复用登录：先用存着的统一认证会话静默换新教务会话（不扫码），
     * 只有它也过期了才回落到出二维码。
     */
    private void silentRelogin(final String user) {
        String casJson = KeystoreHelper.decrypt(prefs.getString("cas_" + user, ""));
        if (casJson.isEmpty()) {
            clearActiveCookies();
            autoStart();
            return;
        }
        tvStatus.setText("正在复用统一认证会话...");
        executor.execute(() -> {
            try {
                Map<String, String> ck = engine.resumeSession(jsonToMap(casJson));
                KbEngine.ScheduleResult res = engine.fetchTerm();
                final String jw = new JSONObject(ck).toString();
                mainHandler.post(() -> {
                    prefs.edit().putString("active_user", user).apply();
                    saveAccount(user, "", jw);
                    saveCasSession(user);
                    setHomeWeek(pid(), res.week);
                    showSchedule(res);
                });
            } catch (Exception e) {
                // CAS 会话也过期了：清掉旧会话与旧统一认证会话，回到扫码
                mainHandler.post(() -> {
                    prefs.edit().remove("cas_" + user).apply();
                    clearActiveCookies();
                    autoStart();
                });
            }
        });
    }

    /** 旧单账号格式迁移到多账号 */
    private void migrateLegacy() {
        String u = prefs.getString("username", "");
        if (!u.isEmpty()) {
            saveAccount(u, prefs.getString("password", ""), prefs.getString("jw_cookies", ""));
            prefs.edit().putString("active_user", u)
                    .remove("username").remove("password").remove("jw_cookies").apply();
        }
    }

    // ==================== 启动流程 ====================

    private void autoStart() {
        migrateLegacy();
        migratePlaintext();
        migrateProfiles();
        String activeU = prefs.getString("active_user", "");
        JSONObject acc = activeU.isEmpty() ? null : findAccount(activeU);
        if (acc == null) {
            String id = prefs.getString("active_profile", "");
            if (!id.isEmpty()) acc = findAccount(pidUser(id));
        }
        if (acc == null) {
            JSONArray arr = getAccounts();
            if (arr.length() > 0) acc = arr.optJSONObject(0);
        }
        if (acc == null) {
            showLogin();
            return;
        }
        final String user = acc.optString("u");
        String rawP = acc.optString("p");
        String rawC = acc.optString("cookies");
        // 降级: 换机/重装/系统重置导致 Keystore 密钥失效时, 清掉解不开的凭据回登录页
        if ((KeystoreHelper.isEncrypted(rawP) && KeystoreHelper.decrypt(rawP).isEmpty())
                || (KeystoreHelper.isEncrypted(rawC) && KeystoreHelper.decrypt(rawC).isEmpty())) {
            saveAccount(user, "", "");
            tvStatus.setText("本地安全密钥已变更，请重新登录");
            showLogin();
            return;
        }
        String pid = pid();
        if (pid.isEmpty()) pid = user;
        // 缓存启动：不联网、不自动刷新，只读本地。
        // 周次按学期起始日 + 今天自动匹配，不再沿用上次同步时服务端认定的周次。
        int matched = KbEngine.currentWeek();
        if (matched < 1) matched = 1;
        if (matched > maxWeek()) matched = maxWeek();
        homeWeek = matched;
        setHomeWeek(pid, matched);

        // 跨周后即使没联网，也按本地整学期缓存把新一周的提醒/静音闹钟排上
        executor.execute(() -> Reminders.rescheduleIfStale(this));

        // 旧版只把按周缓存写到教务当前周（例如 16 周），17 周有课也切不过去：
        // 这里用本地 term_ 整学期缓存补齐缺失周次，纯本地推导，不发任何请求
        fillWeekCachesFromTerm(pid);

        String weekCache = prefs.getString("cache_" + pid + "_" + matched, "");
        if (!weekCache.isEmpty()) {
            loadWeek(matched, false);
            return;
        }
        // 老版本缓存没有按周拆分时，退回整包缓存显示（仍不联网）
        String cache = prefs.getString("cache_" + pid, "");
        if (!cache.isEmpty()) {
            try {
                JSONObject cj = new JSONObject(cache);
                final KbEngine.ScheduleResult cr = KbEngine.fromJson(cj.getJSONObject("data"));
                final String ctime = cj.optString("time", "");
                mainHandler.post(() -> {
                    showSchedule(cr);
                    tvStatus.setText("缓存 " + ctime + " · 手动同步");
                });
                return;
            } catch (Exception ignored) {
            }
        }
        // 有账号没缓存（新建的空课表）：不自动拉，等用户手动同步
        mainHandler.post(this::showEmptyState);
    }

    /**
     * 用本地 term_<档案> 整学期缓存补齐缺失的按周缓存（纯本地推导，绝不联网）。
     * 已有的按周缓存不覆盖，避免把较新的单周同步结果冲掉；顺带把上限按整学期最大周校正。
     */
    private boolean fillWeekCachesFromTerm(String id) {
        String term = prefs.getString("term_" + id, "");
        if (term.isEmpty()) return false;
        try {
            List<KbEngine.Course> all = KbEngine.fromJson(new JSONObject(term)).courses;
            if (all.isEmpty()) return false;
            int limit = termMaxWeek(all);
            if (limit < 1) limit = maxWeek();
            if (prefs.getInt("week_limit_" + id, 0) < limit) {
                prefs.edit().putInt("week_limit_" + id, limit).apply();
            }
            SharedPreferences.Editor e = prefs.edit();
            String time = new SimpleDateFormat("MM-dd HH:mm", Locale.US).format(new Date());
            long now = System.currentTimeMillis();
            boolean dirty = false;
            for (int w = 1; w <= limit; w++) {
                if (!prefs.getString("cache_" + id + "_" + w, "").isEmpty()) continue;
                KbEngine.ScheduleResult wr = new KbEngine.ScheduleResult();
                wr.week = w;
                wr.semStartMs = KbEngine.semStartMs();
                wr.courses = KbEngine.coursesInWeek(all, w);
                JSONObject wj = new JSONObject();
                wj.put("time", time);
                wj.put("data", engine.toJson(wr));
                e.putString("cache_" + id + "_" + w, wj.toString());
                e.putLong("last_fetch_" + id + "_" + w, now);
                dirty = true;
            }
            if (dirty) e.apply();
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    /** 空课表状态：明确告诉用户「不会自动拉教务」，并给出唯一的手动入口 */
    private void showEmptyState() {
        loginPanel.setVisibility(View.GONE);
        schedulePanel.removeAllViews();
        schedulePanel.setVisibility(View.VISIBLE);

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        box.setPadding(dp(24), dp(56), dp(24), dp(16));

        TextView title = new TextView(this);
        title.setText(pname(pid()));
        title.setTextSize(18);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(Theme.text());
        title.setGravity(Gravity.CENTER);
        box.addView(title);

        TextView desc = new TextView(this);
        desc.setText("\n这份课表还没有数据。\n课表不会自动从教务拉取——点下面的按钮手动同步一次，"
                + "之后打开 App 直接看本地缓存。");
        desc.setTextSize(13);
        desc.setTextColor(Theme.sub());
        desc.setLineSpacing(dp(4), 1f);
        desc.setGravity(Gravity.CENTER);
        box.addView(desc);

        Button sync = new Button(this);
        sync.setText("从教务同步课表");
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(20);
        box.addView(sync, lp);
        sync.setOnClickListener(v -> syncNow());

        schedulePanel.addView(box);
        tvAccount.setText(accountTitle(pidUser(pid())) + "　");
        tvAccount.setVisibility(View.VISIBLE);
        tvStatus.setText("未同步 · 课表不自动更新");
    }

    /**
     * 手动同步：只有用户点「同步」或下拉刷新时才会请求教务。
     * 会话失效会先静默续期，续不上才出二维码。
     */
    private void syncNow() {
        if (weekLoading) return;
        final String pid = pid();
        if (pid.isEmpty()) {
            showLogin();
            return;
        }
        final String user = pidUser(pid);
        JSONObject acc = findAccount(user);
        final String cookies = acc == null ? "" : KeystoreHelper.decrypt(acc.optString("cookies"));
        if (cookies.isEmpty()) {
            tvStatus.setText("登录已失效，正在重新登录...");
            silentRelogin(user);
            return;
        }
        weekLoading = true;
        tvStatus.setText("正在拉取整学期课表...");
        Diag.log("同步开始 pid=" + pid + " 学号=" + user + " cookies=" + !cookies.isEmpty());
        // 兜底：无论网络卡住还是任务排队，90 秒后一定结束转圈，不留「假同步中」
        mainHandler.postDelayed(() -> {
            if (weekLoading) {
                weekLoading = false;
                tvStatus.setText("同步超时，请检查网络后重试");
                Diag.log("同步超时：90 秒无结果");
            }
        }, 90000);
        executor.execute(() -> {
            try {
                engine.setJwCookies(jsonToMap(cookies));
                KbEngine.ScheduleResult res = engine.fetchTerm();
                final String jw = new JSONObject(engine.getJwCookies()).toString();
                mainHandler.post(() -> {
                    weekLoading = false;
                    saveAccount(user, "", jw);
                    setHomeWeek(pid, res.week);
                    showSchedule(res);
                });
            } catch (Exception e) {
                mainHandler.post(() -> {
                    weekLoading = false;
                    silentRelogin(user);
                });
            }
        });
    }

    private void showLogin() {
        tvAccount.setVisibility(View.GONE);
        startQrLogin();
    }

    /** 登录其他账号：放弃上一轮等待，重新出码 */
    private void switchToNewLogin() {
        qrLoading = false;
        startQrLogin();
    }

    /** 账号显示名：设过别名显示别名，否则学号 */
    private String aliasOf(String u) {
        String a = prefs.getString("alias_" + u, "");
        return a == null || a.isEmpty() ? u : a;
    }

    /** 带学号的完整标题（别名 · 学号），没别名就只显示学号 */
    private String accountTitle(String u) {
        String a = prefs.getString("alias_" + u, "");
        return a == null || a.isEmpty() ? u : a + " · " + u;
    }

    /** 课表列表（WakeUp 式）：所有课表并列，点一下切换，长按管理，底部可新建 */
    private void switchAccount() {
        migrateProfiles();
        final JSONArray arr = getProfiles();
        final String activeId = pid();

        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(16);
        panel.setPadding(pad, dp(2), pad, dp(2));

        int shown = 0;
        final AlertDialog[] holder = new AlertDialog[1];
        for (int i = 0; i < arr.length(); i++) {
            JSONObject p = arr.optJSONObject(i);
            String id = p == null ? "" : p.optString("id");
            if (id.isEmpty()) continue;
            shown++;
            panel.addView(profileRow(id, id.equals(activeId), holder));
        }
        if (shown == 0) {
            TextView empty = new TextView(this);
            empty.setText("还没有课表，先扫码登录一份");
            empty.setTextSize(13);
            empty.setTextColor(Theme.sub());
            empty.setPadding(dp(4), dp(12), dp(4), dp(12));
            panel.addView(empty);
        }

        TextView add = new TextView(this);
        add.setText("＋ 新建课表（同一账号再加一份）");
        add.setTextSize(14);
        add.setTextColor(Theme.accent());
        add.setPadding(dp(4), dp(14), dp(4), dp(6));
        add.setMinimumHeight(dp(48));
        add.setGravity(Gravity.CENTER_VERTICAL);
        ripple(add);
        panel.addView(add);

        TextView other = new TextView(this);
        other.setText("＋ 登录其他账号");
        other.setTextSize(14);
        other.setTextColor(Theme.accent());
        other.setPadding(dp(4), dp(6), dp(4), dp(14));
        other.setMinimumHeight(dp(48));
        other.setGravity(Gravity.CENTER_VERTICAL);
        ripple(other);
        panel.addView(other);

        ScrollView sc = new ScrollView(this);
        sc.addView(panel);

        AlertDialog dlg = new AlertDialog.Builder(this, Theme.dialogStyle())
                .setTitle("我的课表")
                .setView(sc)
                .setNegativeButton("关闭", null)
                .create();
        add.setOnClickListener(v -> {
            dlg.dismiss();
            newProfile();
        });
        other.setOnClickListener(v -> {
            dlg.dismiss();
            schedulePanel.setVisibility(View.GONE);
            switchToNewLogin();
        });
        holder[0] = dlg;
        dlg.show();
    }

    /** 新建课表：起个名，独立缓存，首次打开提示手动同步 */
    private void newProfile() {
        String user = prefs.getString("active_user", "");
        if (user.isEmpty()) {
            user = pidUser(pid());
        }
        if (user.isEmpty()) {
            Toast.makeText(this, "请先登录一个账号", Toast.LENGTH_SHORT).show();
            return;
        }
        final String account = user;
        int n = 0;
        JSONArray ps = getProfiles();
        for (int i = 0; i < ps.length(); i++) {
            JSONObject p = ps.optJSONObject(i);
            if (p != null && account.equals(p.optString("u"))) n++;
        }
        final EditText et = new EditText(this);
        et.setHint("课表名称，例如「主修」「辅修」「实验班」");
        et.setText("课表 " + (n + 1));
        et.setSingleLine(true);
        int pad = dp(20);
        et.setPadding(pad, dp(8), pad, dp(8));
        new AlertDialog.Builder(this, Theme.dialogStyle())
                .setTitle("新建课表")
                .setMessage("会在账号 " + aliasOf(account) + " 下新增一份独立课表。\n"
                        + "课表不会自动拉取，建好后点「同步」手动获取。")
                .setView(et)
                .setPositiveButton("创建", (d, w) -> {
                    String name = et.getText().toString().trim();
                    String id = createProfile(account, name);
                    switchProfile(id);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 单份课表：名称 + 学号/同步时间/课程数，点击切换，长按管理 */
    private View profileRow(final String id, final boolean active, final AlertDialog[] holder) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(dp(6), dp(10), dp(6), dp(10));
        ripple(row);

        LinearLayout titleLine = new LinearLayout(this);
        titleLine.setOrientation(LinearLayout.HORIZONTAL);
        titleLine.setGravity(Gravity.CENTER_VERTICAL);

        TextView title = new TextView(this);
        title.setText(pname(id));
        title.setTextSize(15);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(Theme.text());
        title.setSingleLine(true);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        titleLine.addView(title, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1));

        if (active) {
            TextView tag = new TextView(this);
            tag.setText("当前");
            tag.setTextSize(11);
            tag.setTextColor(0xFFFFFFFF);
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(Theme.todayBg());
            bg.setCornerRadius(dp(9));
            tag.setBackground(bg);
            tag.setPadding(dp(9), dp(2), dp(9), dp(2));
            titleLine.addView(tag);
        }
        row.addView(titleLine);

        long last = prefs.getLong("last_fetch_" + id, 0);
        int count = cachedCourseCount(id);
        String when = last <= 0 ? "尚未同步"
                : android.text.format.DateFormat.format("MM-dd HH:mm", last).toString() + " 同步";
        TextView sub = new TextView(this);
        sub.setText(pidUser(id) + " · " + when + (count > 0 ? " · " + count + " 门课" : ""));
        sub.setTextSize(12);
        sub.setTextColor(Theme.sub());
        sub.setSingleLine(true);
        sub.setEllipsize(android.text.TextUtils.TruncateAt.END);
        sub.setPadding(0, dp(2), 0, 0);
        row.addView(sub);

        row.setOnClickListener(v -> {
            if (active) {
                Toast.makeText(this, "已经在看这份课表", Toast.LENGTH_SHORT).show();
                return;
            }
            if (holder[0] != null) holder[0].dismiss();
            switchProfile(id);
        });
        row.setOnLongClickListener(v -> {
            if (holder[0] != null) holder[0].dismiss();
            showProfileMenu(id);
            return true;
        });
        return row;
    }

    /** 该课表缓存里有多少门课（读本地缓存，不联网） */
    private int cachedCourseCount(String u) {
        String cache = prefs.getString("cache_" + u, "");
        if (cache.isEmpty()) return 0;
        try {
            JSONObject cj = new JSONObject(cache);
            return KbEngine.fromJson(cj.getJSONObject("data")).courses.size();
        } catch (Exception e) {
            return 0;
        }
    }

    /** 长按课表：重命名 / 删除 */
    private void showProfileMenu(final String id) {
        String[] items = {"重命名", "删除这份课表"};
        new AlertDialog.Builder(this, Theme.dialogStyle())
                .setTitle(pname(id))
                .setItems(items, (d, which) -> {
                    if (which == 0) renameProfile(id);
                    else confirmDeleteProfile(id);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void renameProfile(final String id) {
        final EditText et = new EditText(this);
        et.setText(pname(id));
        et.setHint("课表名称，例如「主修」「辅修」");
        et.setSingleLine(true);
        int pad = dp(20);
        et.setPadding(pad, dp(8), pad, dp(8));
        new AlertDialog.Builder(this, Theme.dialogStyle())
                .setTitle("重命名课表")
                .setView(et)
                .setPositiveButton("保存", (d, w) -> {
                    String name = et.getText().toString().trim();
                    try {
                        JSONArray arr = getProfiles();
                        for (int i = 0; i < arr.length(); i++) {
                            JSONObject p = arr.optJSONObject(i);
                            if (p != null && id.equals(p.optString("id"))) {
                                p.put("n", name);
                                break;
                            }
                        }
                        saveProfiles(arr);
                    } catch (Exception ignored) {
                    }
                    if (id.equals(pid())) {
                        tvStatus.setText(pname(id) + " · 第" + showWeek + "周");
                    }
                    Toast.makeText(this, "已改名为「" + pname(id) + "」", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void confirmDeleteProfile(final String id) {
        boolean active = id.equals(pid());
        boolean last = profileCount(pidUser(id)) <= 1;
        String msg = "将删除「" + pname(id) + "」的本地课表缓存。\n\n";
        if (last) {
            msg += "这是该账号的最后一份课表，删除后会同时清除账号「"
                    + pidUser(id) + "」的登录状态。";
        } else if (active) {
            msg += "这是当前正在看的课表，删除后会切到该账号的其它课表。";
        } else {
            msg += "其他课表不受影响。";
        }
        new AlertDialog.Builder(this, Theme.dialogStyle())
                .setTitle("删除课表")
                .setMessage(msg)
                .setPositiveButton("删除", (d, w) -> {
                    if (last) deleteAccountAndProfile(id);
                    else deleteProfile(id);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private int profileCount(String user) {
        JSONArray arr = getProfiles();
        int n = 0;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject p = arr.optJSONObject(i);
            if (p != null && user.equals(p.optString("u"))) n++;
        }
        return n;
    }

    /** 删掉账号的最后一份课表：连同账号记录、CAS 会话一起清掉 */
    private void deleteAccountAndProfile(String id) {
        String u = pidUser(id);
        deleteProfile(id);
        try {
            JSONArray arr = getAccounts();
            JSONArray keep = new JSONArray();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject a = arr.optJSONObject(i);
                if (a != null && u.equals(a.optString("u"))) continue;
                if (a != null) keep.put(a);
            }
            SharedPreferences.Editor e = prefs.edit().putString("accounts", keep.toString());
            e.remove("alias_" + u).remove("cas_" + u);
            if (u.equals(prefs.getString("active_user", ""))) {
                e.remove("active_user").remove("active_profile");
                e.apply();
                Reminders.clearScheduleState(this);
                schedulePanel.setVisibility(View.GONE);
                homeWeek = 0;
                showWeek = 0;
                showLogin();
                return;
            }
            e.apply();
        } catch (Exception ignored) {
        }
    }

    /** 分享课表为图片: 渲染整个课表面板(标题+日期+网格, 不含状态文字和账号) */
    private void shareSchedule() {
        if (schedulePanel.getVisibility() != View.VISIBLE
                || schedulePanel.getWidth() <= 0 || schedulePanel.getHeight() <= 0) {
            Toast.makeText(this, "暂无课表可分享", Toast.LENGTH_SHORT).show();
            return;
        }
        final int w = schedulePanel.getWidth(), h = schedulePanel.getHeight();
        final Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        c.drawColor(Theme.bg());
        schedulePanel.draw(c);
        final Context app = getApplicationContext();
        executor.execute(() -> {
            try {
                File dir = new File(app.getCacheDir(), "share");
                dir.mkdirs();
                File f = new File(dir, "kb.jpg");
                FileOutputStream fos = new FileOutputStream(f);
                bmp.compress(Bitmap.CompressFormat.JPEG, 92, fos);
                fos.flush();
                fos.close();
                bmp.recycle();
                mainHandler.post(() -> {
                    Intent it = new Intent(Intent.ACTION_SEND);
                    it.setType("image/jpeg");
                    it.putExtra(Intent.EXTRA_STREAM,
                            Uri.parse("content://com.gzist.kebiao.share/kb.jpg"));
                    it.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    startActivity(Intent.createChooser(it, "分享课表"));
                });
            } catch (Exception e) {
                mainHandler.post(() -> Toast.makeText(this, "分享失败，请重试", Toast.LENGTH_SHORT).show());
            }
        });
    }

    /**
     * 整学期课程：优先用登录时抓到的 term_ 数据；没有则合并本地各周缓存
     * （纯本地读取，绝不逐周请求教务）
     */
    private List<KbEngine.Course> semesterCourses() {
        String u = pid();
        String term = prefs.getString("term_" + u, "");
        if (!term.isEmpty()) {
            try {
                List<KbEngine.Course> list = KbEngine.fromJson(new JSONObject(term)).courses;
                if (!list.isEmpty()) return list;
            } catch (Exception ignored) {
            }
        }
        Map<String, KbEngine.Course> m = new LinkedHashMap<>();
        for (int w = 1; w <= maxWeek(); w++) {
            String cache = prefs.getString("cache_" + u + "_" + w, "");
            if (cache.isEmpty()) continue;
            try {
                KbEngine.ScheduleResult r =
                        KbEngine.fromJson(new JSONObject(cache).getJSONObject("data"));
                for (KbEngine.Course c : r.courses) {
                    String key = c.name + "|" + c.room + "|" + c.day + "|" + c.start
                            + "|" + c.end + "|" + c.zcd;
                    if (!m.containsKey(key)) m.put(key, c);
                }
            } catch (Exception ignored) {
            }
        }
        return new ArrayList<>(m.values());
    }

    /** 导出整学期课表为 ICS 日历（纯本地生成，不含学号等个人信息） */
    private void exportIcs() {
        List<KbEngine.Course> courses = semesterCourses();
        if (courses.isEmpty()) {
            Toast.makeText(this, "缺少整学期数据：请下拉刷新一次课表后再导出", Toast.LENGTH_LONG).show();
            return;
        }
        try {
            // 学期起始日与课表/提醒同源，由教务数据动态推算
            Calendar sem = Calendar.getInstance();
            sem.setTimeInMillis(KbEngine.semStartMs());
            String ics = Ics.build(courses, PERIOD_START, PERIOD_END,
                    sem.get(Calendar.YEAR), sem.get(Calendar.MONTH) + 1,
                    sem.get(Calendar.DAY_OF_MONTH));
            File dir = new File(getCacheDir(), "share");
            dir.mkdirs();
            File f = new File(dir, "kb.ics");
            FileOutputStream fos = new FileOutputStream(f);
            fos.write(ics.getBytes("UTF-8"));
            fos.flush();
            fos.close();

            Intent it = new Intent(Intent.ACTION_SEND);
            it.setType("text/calendar");
            it.putExtra(Intent.EXTRA_STREAM,
                    Uri.parse("content://com.gzist.kebiao.share/kb.ics"));
            it.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(it, "导出课表日历"));
        } catch (Exception e) {
            Toast.makeText(this, "导出失败，请重试", Toast.LENGTH_SHORT).show();
        }
    }

    // ==================== 第4批：课表口令 ====================

    /** 把当前显示的这周课表压成口令，复制发给同学（不含学号/姓名） */
    private void makeShareCode() {
        if (lastKb == null || lastKb.courses.isEmpty()) {
            Toast.makeText(this, "暂无课表可分享", Toast.LENGTH_SHORT).show();
            return;
        }
        String code = KbExtra.encode(lastKb.week, lastKb.courses);
        if (code.isEmpty()) {
            Toast.makeText(this, "生成失败，请重试", Toast.LENGTH_SHORT).show();
            return;
        }
        new AlertDialog.Builder(this, Theme.dialogStyle())
                .setTitle("第" + lastKb.week + "周课表口令")
                .setMessage("复制下面这串口令发给同学，对方在「功能 → 导入口令课表」里粘贴即可查看。\n\n"
                        + "口令只包含课程内容，不含学号、姓名、密码等信息。\n\n"
                        + code)
                .setPositiveButton("复制", (d, w) -> {
                    copyText(code);
                    Toast.makeText(this, "口令已复制", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    private void copyText(String text) {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("课表口令", text));
        } catch (Exception ignored) {
        }
    }

    /** 粘贴口令查看别人的课表：只读展示，不写入本地课表、不入库 */
    private void importCode() {
        EditText et = new EditText(this);
        et.setHint("粘贴课表口令（KB2. 开头）");
        et.setTextColor(Theme.text());
        et.setHintTextColor(Theme.faint());
        et.setTextSize(14);
        et.setMinLines(3);
        et.setGravity(Gravity.TOP | Gravity.START);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(20);
        box.setPadding(pad, dp(8), pad, 0);
        box.addView(et);
        final AlertDialog dlg = new AlertDialog.Builder(this, Theme.dialogStyle())
                .setTitle("导入口令课表")
                .setView(box)
                .setPositiveButton("查看", null)
                .setNegativeButton("取消", null)
                .create();
        dlg.setOnShowListener(x -> dlg.getButton(AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener(v -> {
                    String raw = et.getText().toString().trim();
                    KbExtra.Result r = KbExtra.decode(raw);
                    if (r == null) {
                        Toast.makeText(this, "口令无效或已损坏", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    dlg.dismiss();
                    showImported(r, raw);
                }));
        dlg.show();
    }

    /** 口令课表只读预览；code 非空时提供「保存」入口 */
    private void showImported(KbExtra.Result r, String code) {
        List<KbEngine.Course> list = new ArrayList<>(r.courses);
        Collections.sort(list, (a, b) -> a.day != b.day ? a.day - b.day : a.start - b.start);
        final boolean canSave = code != null && !code.isEmpty();

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(20);
        box.setPadding(pad, dp(10), pad, dp(6));
        TextView note = new TextView(this);
        note.setText(canSave ? "只读预览，不会覆盖你的课表；可保存后随时查看"
                : "只读预览，未写入本地课表");
        note.setTextSize(11);
        note.setTextColor(Theme.faint());
        note.setPadding(0, 0, 0, dp(6));
        box.addView(note);
        for (KbEngine.Course c : list) {
            TextView row = new TextView(this);
            StringBuilder sb = new StringBuilder();
            sb.append("周").append(DAY_CH[c.day]).append("  ")
                    .append(c.start);
            if (c.end > c.start) sb.append("-").append(c.end);
            sb.append("节  ").append(c.name);
            if (!c.room.isEmpty()) sb.append("  @").append(c.room);
            row.setText(sb.toString());
            row.setTextSize(14);
            row.setTextColor(Theme.text());
            row.setPadding(0, dp(7), 0, dp(7));
            box.addView(row);
        }
        ScrollView sc = new ScrollView(this);
        sc.addView(box);
        AlertDialog.Builder b = new AlertDialog.Builder(this, Theme.dialogStyle())
                .setTitle("第" + r.week + "周课表（口令导入）")
                .setView(sc);
        if (canSave) {
            b.setPositiveButton("保存", (d, w) -> saveImport(code, r));
        }
        b.setNegativeButton("关闭", null);
        b.show();
    }

    // ==================== 已保存的口令课表 ====================

    private JSONArray getImports() {
        try {
            return new JSONArray(prefs.getString("imports", "[]"));
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    private void saveImport(String code, KbExtra.Result r) {
        try {
            JSONArray arr = getImports();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o != null && code.equals(o.optString("code"))) {
                    Toast.makeText(this, "该口令已保存过", Toast.LENGTH_SHORT).show();
                    return;
                }
            }
            JSONObject o = new JSONObject();
            o.put("id", System.currentTimeMillis());
            o.put("code", code);
            o.put("week", r.week);
            o.put("count", r.courses.size());
            o.put("time", new SimpleDateFormat("MM-dd HH:mm", Locale.US).format(new Date()));
            arr.put(o);
            prefs.edit().putString("imports", arr.toString()).apply();
            Toast.makeText(this, "已保存，可在「已导入的课表」中查看", Toast.LENGTH_SHORT).show();
        } catch (Exception ignored) {
        }
    }

    /** 已保存口令列表：点行查看，右侧删除 */
    private void showImports() {
        JSONArray arr = getImports();
        if (arr.length() == 0) {
            Toast.makeText(this, "还没有保存的口令课表", Toast.LENGTH_SHORT).show();
            return;
        }
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(20);
        box.setPadding(pad, dp(4), pad, dp(4));

        final AlertDialog listDlg = new AlertDialog.Builder(this, Theme.dialogStyle())
                .setTitle("已导入的课表")
                .setNegativeButton("关闭", null)
                .create();

        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            final String code = o.optString("code", "");
            final long id = o.optLong("id", 0);

            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(2), dp(8), 0, dp(8));

            LinearLayout txt = new LinearLayout(this);
            txt.setOrientation(LinearLayout.VERTICAL);
            TextView t = new TextView(this);
            t.setText("第" + o.optInt("week", 0) + "周课表");
            t.setTextSize(15);
            t.setTextColor(Theme.text());
            txt.addView(t);
            TextView s = new TextView(this);
            s.setText(o.optInt("count", 0) + " 门课 · 保存于 " + o.optString("time", ""));
            s.setTextSize(11);
            s.setTextColor(Theme.faint());
            s.setPadding(0, dp(2), 0, 0);
            txt.addView(s);
            txt.setOnClickListener(v -> {
                KbExtra.Result r = KbExtra.decode(code);
                if (r == null) {
                    Toast.makeText(this, "口令已损坏", Toast.LENGTH_SHORT).show();
                } else {
                    showImported(r, null);
                }
            });
            row.addView(txt, new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1));

            TextView del = new TextView(this);
            del.setText("删除");
            del.setTextSize(13);
            del.setTextColor(0xFFFF6B6B);
            del.setPadding(dp(12), dp(4), dp(4), dp(4));
            del.setOnClickListener(v -> {
                listDlg.dismiss();
                confirmDeleteImport(id);
            });
            row.addView(del);
            box.addView(row);
        }
        ScrollView sc = new ScrollView(this);
        sc.addView(box);
        listDlg.setView(sc);
        listDlg.show();
    }

    private void confirmDeleteImport(long id) {
        new AlertDialog.Builder(this, Theme.dialogStyle())
                .setTitle("删除导入的课表")
                .setMessage("删除后不可恢复，确定删除？")
                .setPositiveButton("删除", (d, w) -> {
                    try {
                        JSONArray arr = getImports();
                        JSONArray out = new JSONArray();
                        for (int i = 0; i < arr.length(); i++) {
                            JSONObject o = arr.optJSONObject(i);
                            if (o != null && o.optLong("id", 0) != id) out.put(o);
                        }
                        prefs.edit().putString("imports", out.toString()).apply();
                        Toast.makeText(this, "已删除", Toast.LENGTH_SHORT).show();
                        showImports();
                    } catch (Exception ignored) {
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    // ==================== 第5批：课程频次统计 ====================

    private void showStats() {
        List<KbEngine.Course> courses = semesterCourses();
        if (courses.isEmpty()) {
            Toast.makeText(this, "缺少整学期数据：请下拉刷新课表后再试", Toast.LENGTH_LONG).show();
            return;
        }
        TextView tv = new TextView(this);
        tv.setText(KbExtra.statsText(courses));
        tv.setTextSize(13);
        tv.setTextColor(Theme.text());
        tv.setLineSpacing(dp(2), 1f);
        int pad = dp(20);
        tv.setPadding(pad, dp(10), pad, dp(6));
        ScrollView sc = new ScrollView(this);
        sc.addView(tv);
        new AlertDialog.Builder(this, Theme.dialogStyle())
                .setTitle("课程统计（整学期）")
                .setView(sc)
                .setPositiveButton("关闭", null)
                .show();
    }

    // ==================== 第6批：学期热力图 ====================

    private void showHeatmap() {
        List<KbEngine.Course> courses = semesterCourses();
        if (courses.isEmpty()) {
            Toast.makeText(this, "缺少整学期数据：请下拉刷新课表后再试", Toast.LENGTH_LONG).show();
            return;
        }
        int[][] heat = KbExtra.heat(courses);

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(16);
        box.setPadding(pad, dp(6), pad, dp(4));

        TextView note = new TextView(this);
        note.setText(maxWeek() + " 周 × 7 天，按整学期数据本地推导");
        note.setTextSize(11);
        note.setTextColor(Theme.faint());
        note.setPadding(0, 0, 0, dp(6));
        box.addView(note);

        box.addView(heatRow(null, null));
        for (int w = 1; w <= maxWeek(); w++) {
            Integer[] counts = new Integer[7];
            for (int d = 1; d <= 7; d++) counts[d - 1] = heat[w][d];
            box.addView(heatRow(String.valueOf(w), counts));
        }

        // 图例
        LinearLayout legend = new LinearLayout(this);
        legend.setOrientation(LinearLayout.HORIZONTAL);
        legend.setGravity(Gravity.CENTER_VERTICAL);
        legend.setPadding(0, dp(8), 0, 0);
        TextView less = new TextView(this);
        less.setText("少 ");
        less.setTextSize(11);
        less.setTextColor(Theme.faint());
        legend.addView(less);
        for (int n = 0; n <= 8; n += 2) {
            View sq = new View(this);
            GradientDrawable g = new GradientDrawable();
            g.setColor(heatColor(n));
            g.setCornerRadius(dp(2));
            sq.setBackground(g);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(14), dp(14));
            lp.rightMargin = dp(3);
            legend.addView(sq, lp);
        }
        TextView more = new TextView(this);
        more.setText(" 多（每格数字 = 当天节数）");
        more.setTextSize(11);
        more.setTextColor(Theme.faint());
        legend.addView(more);
        box.addView(legend);

        ScrollView sc = new ScrollView(this);
        sc.addView(box);
        new AlertDialog.Builder(this, Theme.dialogStyle())
                .setTitle("学期热力图")
                .setView(sc)
                .setPositiveButton("关闭", null)
                .show();
    }

    /** 热力图一行：首列为周次（header 传 null 时是星期表头） */
    private LinearLayout heatRow(String weekLabel, Integer[] counts) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(22));
        rlp.topMargin = dp(2);
        row.setLayoutParams(rlp);

        TextView label = new TextView(this);
        label.setGravity(Gravity.CENTER);
        label.setTextSize(11);
        label.setTextColor(Theme.label());
        if (counts == null) {
            label.setText("周");
        } else {
            label.setText(weekLabel);
            if (weekLabel != null && weekLabel.equals(String.valueOf(showWeek))) {
                label.setTextColor(Theme.accent());
            }
        }
        row.addView(label, new LinearLayout.LayoutParams(0, dp(22), 0.7f));

        for (int i = 0; i < 7; i++) {
            TextView cell = new TextView(this);
            cell.setGravity(Gravity.CENTER);
            cell.setTextSize(9);
            cell.setTextColor(Theme.text());
            GradientDrawable bg = new GradientDrawable();
            bg.setCornerRadius(dp(3));
            if (counts == null) {
                cell.setText(DAY_CH[i + 1]);
                cell.setTextSize(10);
                cell.setTextColor(Theme.label());
                bg.setColor(0x00000000);
            } else {
                int n = counts[i] == null ? 0 : counts[i];
                bg.setColor(heatColor(n));
                cell.setText(n > 0 ? String.valueOf(n) : "");
            }
            cell.setBackground(bg);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(20), 1f);
            lp.leftMargin = dp(2);
            lp.topMargin = dp(1);
            row.addView(cell, lp);
        }
        return row;
    }

    /** 节数 -> 热度色（透明度越深课越多） */
    private int heatColor(int n) {
        int rgb = Theme.accent();
        int a = n <= 0 ? 0x12 : Math.min(0xE6, 0x28 + n * 0x1E);
        return (a << 24) | (rgb & 0x00FFFFFF);
    }

    // ==================== 每周课时曲线（纯本地，复用热力图数据） ====================

    private void showCurve() {
        List<KbEngine.Course> courses = semesterCourses();
        if (courses.isEmpty()) {
            Toast.makeText(this, "缺少整学期数据：请下拉刷新课表后再试", Toast.LENGTH_LONG).show();
            return;
        }
        int[][] heat = KbExtra.heat(courses);
        int[] wk = new int[maxWeek() + 1];
        int max = 0, busyWeek = 0, activeWeeks = 0, total = 0;
        for (int w = 1; w <= maxWeek(); w++) {
            for (int d = 1; d <= 7; d++) wk[w] += heat[w][d];
            total += wk[w];
            if (wk[w] > 0) activeWeeks++;
            if (wk[w] > max) {
                max = wk[w];
                busyWeek = w;
            }
        }
        int cur = showWeek > 0 ? showWeek : (homeWeek > 0 ? homeWeek : 1);

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(16);
        box.setPadding(pad, dp(6), pad, dp(4));

        TextView summary = new TextView(this);
        summary.setText("学期共 " + total + " 节 · " + activeWeeks + " 周有课"
                + (busyWeek > 0 ? " · 最忙第 " + busyWeek + " 周（" + max + " 节）" : "")
                + (activeWeeks > 0 ? " · 有课周平均 " + (total / activeWeeks) + " 节" : ""));
        summary.setTextSize(12);
        summary.setTextColor(Theme.faint());
        summary.setPadding(0, 0, 0, dp(10));
        box.addView(summary);

        HeatmapLineChartView chart = new HeatmapLineChartView(this);
        chart.setData(heat, cur);
        HorizontalScrollView hsv = new HorizontalScrollView(this);
        hsv.addView(chart);
        box.addView(hsv);

        TextView note = new TextView(this);
        note.setText("7 条曲线 = 周一~周日，纵轴为当天节数；按整学期数据本地推导");
        note.setTextSize(11);
        note.setTextColor(Theme.faint());
        note.setPadding(0, dp(8), 0, 0);
        box.addView(note);

        new AlertDialog.Builder(this, Theme.dialogStyle())
                .setTitle("每周课时曲线")
                .setView(box)
                .setPositiveButton("关闭", null)
                .show();
    }

    // ==================== 学期进度倒计时（纯本地日期计算） ====================

    private void showProgress() {
        // 学期起始日由教务数据动态推算并本地缓存（KbEngine.semStartMs）
        long startMs = KbEngine.semStartMs();
        int totalDays = maxWeek() * 7;
        long now = System.currentTimeMillis();
        int passed = (int) ((now - startMs) / 86400000L) + 1;
        passed = Math.max(0, Math.min(totalDays, passed));
        int left = totalDays - passed;
        int pct = passed * 100 / totalDays;
        int week = KbEngine.currentWeek();
        Calendar c = Calendar.getInstance();
        int dow = c.get(Calendar.DAY_OF_WEEK) == Calendar.SUNDAY
                ? 7 : c.get(Calendar.DAY_OF_WEEK) - 1;
        Calendar e = Calendar.getInstance();
        e.setTimeInMillis(startMs);
        e.add(Calendar.DAY_OF_YEAR, totalDays - 1);

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(20);
        box.setPadding(pad, dp(8), pad, dp(4));

        TextView tv = new TextView(this);
        tv.setText(String.format(Locale.US,
                "今天是第 %d 周 · 周%s\n学期已过 %d 天（%d%%）· 还剩 %d 天（约 %d 周）\n学期结束：%d 月 %d 日",
                week, DAY_CH[dow], passed, pct, left, (left + 6) / 7,
                e.get(Calendar.MONTH) + 1, e.get(Calendar.DAY_OF_MONTH)));
        tv.setTextSize(14);
        tv.setTextColor(Theme.text());
        tv.setLineSpacing(dp(4), 1f);
        box.addView(tv);

        // 进度条：底色轨道 + 已过期部分填充
        LinearLayout track = new LinearLayout(this);
        track.setOrientation(LinearLayout.HORIZONTAL);
        GradientDrawable trackBg = new GradientDrawable();
        trackBg.setCornerRadius(dp(5));
        trackBg.setColor((Theme.faint() & 0x00FFFFFF) | 0x33000000);
        track.setBackground(trackBg);
        View fill = new View(this);
        GradientDrawable fillBg = new GradientDrawable();
        fillBg.setCornerRadius(dp(5));
        fillBg.setColor(Theme.accent());
        fill.setBackground(fillBg);
        track.addView(fill, new LinearLayout.LayoutParams(0, dp(10), Math.max(pct, 1)));
        track.addView(new View(this),
                new LinearLayout.LayoutParams(0, dp(10), Math.max(100 - pct, 1)));
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(10));
        tlp.topMargin = dp(14);
        box.addView(track, tlp);

        new AlertDialog.Builder(this, Theme.dialogStyle())
                .setTitle("学期进度")
                .setView(box)
                .setPositiveButton("关闭", null)
                .show();
    }

    /** 功能面板：按「课表 / 分享与导出 / 学习数据 / 提醒 / 账号」分组卡片排列 */
    private void showFeatureDialog() {
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(20);
        panel.setPadding(pad, 0, pad, dp(4));

        // 条目较多，包一层 ScrollView，避免底部按钮（含测试项）被弹窗高度裁掉
        ScrollView sc = new ScrollView(this);
        sc.addView(panel);

        AlertDialog dlg = new AlertDialog.Builder(this, Theme.dialogStyle())
                .setTitle("功能")
                .setView(sc)
                .setNegativeButton("关闭", null)
                .create();

        boolean atHome = homeWeek > 0 && showWeek == homeWeek;
        String activePid = pid();
        LinearLayout gKb = addGroup(panel, "课表");
        addRow(gKb, actionRow("回到本周",
                homeWeek <= 0 ? "尚未获取本周周次"
                        : atHome ? "已在第 " + homeWeek + " 周"
                        : "当前浏览第 " + showWeek + " 周，点击返回第 " + homeWeek + " 周",
                v -> {
                    dlg.dismiss();
                    if (homeWeek <= 0) {
                        Toast.makeText(this, "课表还没加载完成", Toast.LENGTH_SHORT).show();
                    } else if (showWeek != homeWeek) {
                        loadWeek(homeWeek, false);
                    }
                }));
        addRow(gKb, actionRow("我的课表", activePid.isEmpty() ? "还没有保存的课表"
                        : "当前：" + pname(activePid), v -> {
            dlg.dismiss();
            switchAccount();
        }));
        addRow(gKb, actionRow("拉取整学期课表", "一次拉完本学期，每一周都写进本地缓存", v -> {
            dlg.dismiss();
            syncNow();
        }));
        addRow(gKb, actionRow("登录诊断日志", "扫码 / 换票每一步的服务端返回", v -> {
            dlg.dismiss();
            showDiagDialog();
        }));
        addRow(gKb, actionRow("客户端 IP",
                !prefs.getString("manual_ip", "").isEmpty()
                        ? "手动：" + prefs.getString("manual_ip", "")
                        : ("自动：" + (QrLogin.getClientIp().isEmpty() ? "未取到" : QrLogin.getClientIp())),
                v -> {
                    dlg.dismiss();
                    editClientIp();
                }));

        // ---- 账号与学期：集中展示，不用各处翻 ----
        LinearLayout gInfo = addGroup(panel, "账号与学期");
        String infoUser = pidUser(activePid);
        addRow(gInfo, infoRow("账号", infoUser.isEmpty() ? "未登录" : infoUser));
        addRow(gInfo, infoRow("当前课表", activePid.isEmpty() ? "还没有保存的课表" : pname(activePid)));
        addRow(gInfo, infoRow("本周", homeWeek > 0 ? "第 " + homeWeek + " 周" : "尚未同步"));
        addRow(gInfo, infoRow("学期起算日", new SimpleDateFormat("yyyy/MM/dd", Locale.US)
                .format(new Date(KbEngine.semStartMs()))));
        addRow(gInfo, actionRow("按日期查看", "点开某一天，只看当天的课", v -> {
            dlg.dismiss();
            showDayView();
        }));
        addRow(gInfo, actionRow("重新推算学期起算日", "课表周次不对时用：清掉缓存，下次同步按课程日期重算",
                v -> {
                    dlg.dismiss();
                    KbEngine.clearSemStart(this);
                    prefs.edit().putBoolean("need_resync", true).apply();
                    Toast.makeText(this, "已清除起算日缓存，请点「拉取整学期课表」重新同步",
                            Toast.LENGTH_LONG).show();
                }));

        // ---- 外观：六套主题 + 组件配色 ----
        LinearLayout gLook = addGroup(panel, "外观");
        addRow(gLook, actionRow("应用主题", "当前：" + Theme.NAMES[Theme.index()], v -> {
            dlg.dismiss();
            showThemeDialog();
        }));
        int wt = Theme.widgetTheme(this);
        addRow(gLook, actionRow("桌面组件配色", wt == 0 ? "跟随应用主题"
                : ("独立：" + Theme.NAMES[Math.min(Theme.NAMES.length - 1, wt - 1)]), v -> {
            dlg.dismiss();
            showWidgetThemeDialog();
        }));

        LinearLayout gShare = addGroup(panel, "分享与导出");
        addRow(gShare, actionRow("分享 / 导出", "课表图片 · 日历文件", v -> {
            dlg.dismiss();
            showShareDialog();
        }));

        LinearLayout gBak = addGroup(panel, "备份与迁移");
        addRow(gBak, actionRow("导出备份", "保存到本机，或直接分享给别的手机", v -> {
            dlg.dismiss();
            new AlertDialog.Builder(this, Theme.dialogStyle())
                    .setTitle("导出备份")
                    .setItems(new String[]{"保存到本机", "分享到其它 App（微信 / 网盘）"}, (d2, w) -> {
                        if (w == 0) exportBackup();
                        else shareBackup();
                    })
                    .setNegativeButton("取消", null)
                    .show();
        }));
        addRow(gBak, actionRow("导入备份", "换机后恢复课表，不含登录状态", v -> {
            dlg.dismiss();
            importBackup();
        }));

        LinearLayout gCsv = addGroup(panel, "表格互通");
        addRow(gCsv, actionRow("导出表格", "CSV / 原生 Excel，Excel、WPS 都能直接打开", v -> {
            dlg.dismiss();
            new AlertDialog.Builder(this, Theme.dialogStyle())
                    .setTitle("导出表格")
                    .setItems(new String[]{"CSV（通用）", "Excel（.xlsx）"}, (d2, w) -> {
                        if (w == 0) exportCsv();
                        else exportXlsx();
                    })
                    .setNegativeButton("取消", null)
                    .show();
        }));
        addRow(gCsv, actionRow("导入表格 / 日历", "自动识别 CSV / Excel / ICS，落成一份新课表", v -> {
            dlg.dismiss();
            importCsv();
        }));

        LinearLayout gNotif = addGroup(panel, "提醒");
        addRow(gNotif, switchRow("上课自动静音", "只静音铃声和通知音，下课恢复（不动免打扰）",
                prefs.getBoolean("auto_mute", false), (b, on) -> {
                    prefs.edit().putBoolean("auto_mute", on).apply();
                    if (on) {
                        Toast.makeText(this, "上课静音铃声，下课恢复原音量", Toast.LENGTH_SHORT).show();
                        if (lastKb != null && lastKb.week == homeWeek) scheduleReminders(lastKb);
                    } else {
                        Reminders.cancelMute(this);
                    }
                }));

        LinearLayout gWidget = addGroup(panel, "桌面组件");
        addRow(gWidget, switchRow("秒级倒计时", "关闭后只显示「约 N 分钟」，更省电",
                prefs.getBoolean("widget_seconds", true), (b, on) -> {
                    prefs.edit().putBoolean("widget_seconds", on).apply();
                    KbWidgetProvider.refreshAll(this);
                }));

        dlg.show();
    }

    /** 只读信息行：左边标题，右边值（账号 / 学期信息集中展示用） */
    private LinearLayout infoRow(String title, String value) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(44));
        row.setPadding(dp(2), dp(8), 0, dp(8));
        TextView t = new TextView(this);
        t.setText(title);
        t.setTextSize(14);
        t.setTextColor(Theme.sub());
        row.addView(t, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        TextView v = new TextView(this);
        v.setText(value == null || value.isEmpty() ? "—" : value);
        v.setTextSize(13);
        v.setTextColor(Theme.text());
        v.setGravity(Gravity.END);
        v.setSingleLine(true);
        v.setEllipsize(android.text.TextUtils.TruncateAt.END);
        v.setMaxWidth(dp(200));
        row.addView(v);
        return row;
    }

    /** 六套主题选择，选中后整页重建 */
    private void showThemeDialog() {
        String[] items = new String[Theme.NAMES.length];
        for (int i = 0; i < items.length; i++) {
            items[i] = (i == Theme.index() ? "✓ " : "    ") + Theme.NAMES[i];
        }
        new AlertDialog.Builder(this, Theme.dialogStyle())
                .setTitle("应用主题")
                .setItems(items, (d, w) -> {
                    if (w == Theme.index()) return;
                    Theme.setIndex(this, w);
                    recreate();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 桌面组件配色：跟随应用 / 独立指定 */
    private void showWidgetThemeDialog() {
        int cur = Theme.widgetTheme(this);
        String[] items = new String[Theme.NAMES.length + 1];
        items[0] = (cur == 0 ? "✓ " : "    ") + "跟随应用主题";
        for (int i = 0; i < Theme.NAMES.length; i++) {
            items[i + 1] = (cur == i + 1 ? "✓ " : "    ") + Theme.NAMES[i];
        }
        new AlertDialog.Builder(this, Theme.dialogStyle())
                .setTitle("桌面组件配色")
                .setItems(items, (d, w) -> {
                    Theme.setWidgetTheme(this, w);
                    KbWidgetProvider.refreshAll(this);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 按日期查看：逐日浏览，只列当天的课；数据取自整学期缓存，不联网 */
    private void showDayView() {
        final List<KbEngine.Course> all = semesterCourses();
        if (all.isEmpty()) {
            Toast.makeText(this, "还没有整学期缓存，请先「拉取整学期课表」", Toast.LENGTH_SHORT).show();
            return;
        }
        final Calendar cur = Calendar.getInstance();
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(18), dp(6), dp(18), dp(8));

        final TextView tvDate = new TextView(this);
        tvDate.setTextSize(16);
        tvDate.setTypeface(Typeface.DEFAULT_BOLD);
        tvDate.setTextColor(Theme.text());
        tvDate.setGravity(Gravity.CENTER);
        panel.addView(tvDate);

        LinearLayout nav = new LinearLayout(this);
        nav.setOrientation(LinearLayout.HORIZONTAL);
        nav.setPadding(0, dp(8), 0, dp(4));
        TextView prev = new TextView(this);
        prev.setText("‹ 前一天");
        prev.setTextSize(13);
        prev.setTextColor(Theme.accent());
        prev.setGravity(Gravity.CENTER);
        prev.setPadding(0, dp(8), 0, dp(8));
        ripple(prev);
        TextView todayBtn = new TextView(this);
        todayBtn.setText("今天");
        todayBtn.setTextSize(13);
        todayBtn.setTextColor(Theme.accent());
        todayBtn.setGravity(Gravity.CENTER);
        TextView next = new TextView(this);
        next.setText("后一天 ›");
        next.setTextSize(13);
        next.setTextColor(Theme.accent());
        next.setGravity(Gravity.CENTER);
        next.setPadding(0, dp(8), 0, dp(8));
        ripple(todayBtn);
        ripple(next);
        nav.addView(prev, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        nav.addView(todayBtn, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        nav.addView(next, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        panel.addView(nav);

        final LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        ScrollView sc = new ScrollView(this);
        sc.addView(list);
        panel.addView(sc, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(260)));

        final Runnable render = () -> {
            tvDate.setText(new SimpleDateFormat("yyyy/MM/dd", Locale.US).format(cur.getTime())
                    + " · " + dayName(cur));
            list.removeAllViews();
            int dow = ((cur.get(Calendar.DAY_OF_WEEK) + 5) % 7) + 1;
            int week = KbEngine.weekOfDate(cur.getTimeInMillis());
            List<KbEngine.Course> day = new ArrayList<>();
            for (KbEngine.Course c : all) {
                if (c == null || c.day != dow) continue;
                java.util.TreeSet<Integer> ws = Ics.weeksOf(c.zcd);
                if (ws.isEmpty() || ws.contains(week)) day.add(c);
            }
            Collections.sort(day, (a, b) -> a.start - b.start);
            if (day.isEmpty()) {
                TextView empty = new TextView(this);
                empty.setText("这天没有课");
                empty.setTextSize(13);
                empty.setTextColor(Theme.sub());
                empty.setGravity(Gravity.CENTER);
                empty.setPadding(0, dp(24), 0, dp(24));
                list.addView(empty);
                return;
            }
            for (KbEngine.Course c : day) {
                LinearLayout item = new LinearLayout(this);
                item.setOrientation(LinearLayout.VERTICAL);
                item.setPadding(dp(4), dp(8), dp(4), dp(8));
                TextView t = new TextView(this);
                t.setText(Reminders.PERIOD_START[c.start] + "-" + Reminders.PERIOD_END[c.end]
                        + "  " + c.name);
                t.setTextSize(14);
                t.setTextColor(Theme.text());
                t.setTypeface(Typeface.DEFAULT_BOLD);
                item.addView(t);
                StringBuilder info = new StringBuilder("第 " + c.start + "-" + c.end + " 节");
                if (!c.room.isEmpty()) info.append(" · ").append(c.room);
                if (!c.teacher.isEmpty()) info.append(" · ").append(c.teacher);
                TextView d = new TextView(this);
                d.setText(info);
                d.setTextSize(11);
                d.setTextColor(Theme.sub());
                d.setPadding(0, dp(2), 0, 0);
                item.addView(d);
                list.addView(item);
            }
        };
        prev.setOnClickListener(v -> {
            cur.add(Calendar.DAY_OF_YEAR, -1);
            render.run();
        });
        next.setOnClickListener(v -> {
            cur.add(Calendar.DAY_OF_YEAR, 1);
            render.run();
        });
        todayBtn.setOnClickListener(v -> {
            Calendar t = Calendar.getInstance();
            cur.set(t.get(Calendar.YEAR), t.get(Calendar.MONTH), t.get(Calendar.DAY_OF_MONTH));
            render.run();
        });
        render.run();

        new AlertDialog.Builder(this, Theme.dialogStyle())
                .setView(panel)
                .setNegativeButton("关闭", null)
                .show();
    }

    private String dayName(Calendar d) {
        String[] names = {"", "周一", "周二", "周三", "周四", "周五", "周六", "周日"};
        return names[((d.get(Calendar.DAY_OF_WEEK) + 5) % 7) + 1];
    }

    // ==================== 备份导出 / 导入（多课表互通） ====================

    private static final int REQ_BACKUP_EXPORT = 1001;
    private static final int REQ_BACKUP_IMPORT = 1002;

    private void exportBackup() {
        try {
            Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            // 用 octet-stream，系统才不会给 .kbbak 再补一个 .json
            i.setType("application/octet-stream");
            i.putExtra(Intent.EXTRA_TITLE, "课表备份-"
                    + new SimpleDateFormat("MMdd-HHmm", Locale.US).format(new Date()) + ".kbbak");
            startActivityForResult(i, REQ_BACKUP_EXPORT);
        } catch (Exception e) {
            Toast.makeText(this, "当前系统没有文件选择器，无法导出", Toast.LENGTH_SHORT).show();
        }
    }

    private void importBackup() {
        try {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("*/*");
            startActivityForResult(i, REQ_BACKUP_IMPORT);
        } catch (Exception e) {
            Toast.makeText(this, "当前系统没有文件选择器，无法导入", Toast.LENGTH_SHORT).show();
        }
    }

    private String readText(android.net.Uri uri) throws Exception {
        java.io.InputStream in = getContentResolver().openInputStream(uri);
        if (in == null) throw new Exception("无法读取文件");
        java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
        in.close();
        return new String(bo.toByteArray(), "UTF-8");
    }

    private void writeText(android.net.Uri uri, String text) throws Exception {
        java.io.OutputStream out = getContentResolver().openOutputStream(uri, "wt");
        if (out == null) throw new Exception("无法写入文件");
        out.write(text.getBytes("UTF-8"));
        out.flush();
        out.close();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null || data.getData() == null) return;
        final android.net.Uri uri = data.getData();

        if (requestCode == REQ_BACKUP_EXPORT) {
            executor.execute(() -> {
                try {
                    String json = BackupIO.exportJson(this);
                    writeText(uri, json);
                    mainHandler.post(() -> Toast.makeText(this,
                            "备份已导出（" + (json.length() / 1024) + " KB）", Toast.LENGTH_LONG).show());
                } catch (Exception e) {
                    mainHandler.post(() -> Toast.makeText(this,
                            "导出失败：" + e.getMessage(), Toast.LENGTH_LONG).show());
                }
            });
        } else if (requestCode == REQ_BACKUP_IMPORT) {
            final String json;
            try {
                json = readText(uri);
                BackupIO.validate(json);   // 只校验格式，确认后再让用户选合并/替换
            } catch (Exception e) {
                Toast.makeText(this, "导入失败：" + e.getMessage(), Toast.LENGTH_LONG).show();
                return;
            }
            new AlertDialog.Builder(this, Theme.dialogStyle())
                    .setTitle("导入课表备份")
                    .setMessage(backupSummary(json) + "\n\n"
                            + "· 合并：保留本机现有课表，只补缺的\n"
                            + "· 替换：清空本机课表再导入（会清掉当前登录状态）\n\n"
                            + "备份不含登录会话，导入后要更新课表需要在本机重新扫码。")
                    .setPositiveButton("合并", (d, w) -> applyImport(json, true))
                    .setNeutralButton("替换", (d, w) -> applyImport(json, false))
                    .setNegativeButton("取消", null)
                    .show();
        } else if (requestCode == REQ_CSV_IMPORT) {
            try {
                byte[] raw = readBytes(uri);
                List<KbEngine.Course> list;
                String name = "CSV 课表";
                // xlsx 本质是 zip，头两字节固定是 PK；ICS 是纯文本日历；其余按 CSV/TSV 读
                if (raw.length > 2 && raw[0] == 0x50 && raw[1] == 0x4B) {
                    list = KbXlsx.read(new java.io.ByteArrayInputStream(raw));
                } else {
                    String txt = new String(raw, "UTF-8");
                    if (txt.contains("BEGIN:VCALENDAR") || txt.contains("BEGIN:VEVENT")) {
                        list = KbIcs.parse(txt);
                        name = "ICS 课表";
                    } else {
                        list = KbCsv.parse(txt);
                    }
                }
                if (list.isEmpty()) {
                    Toast.makeText(this, "没有识别到课程：表格需含「课程名称 / 星期 / 节次」，ICS 需含 VEVENT",
                            Toast.LENGTH_LONG).show();
                    return;
                }
                applyCsv(list, name);
            } catch (Exception e) {
                Toast.makeText(this, "导入失败：" + e.getMessage(), Toast.LENGTH_LONG).show();
            }
        }
    }

    /** 分享备份：写进缓存目录，用内置 ShareProvider 以 content:// 临时授权发出去 */
    private void shareBackup() {
        try {
            String json = BackupIO.exportJson(this);
            File dir = new File(getCacheDir(), "share");
            dir.mkdirs();
            File f = new File(dir, "kb.kbbak");
            FileOutputStream fos = new FileOutputStream(f);
            fos.write(json.getBytes("UTF-8"));
            fos.flush();
            fos.close();

            Intent it = new Intent(Intent.ACTION_SEND);
            it.setType("application/octet-stream");
            it.putExtra(Intent.EXTRA_STREAM,
                    Uri.parse("content://com.gzist.kebiao.share/kb.kbbak"));
            it.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(it, "分享课表备份"));
        } catch (Exception e) {
            Toast.makeText(this, "分享失败：" + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private static final int REQ_CSV_IMPORT = 1004;

    /** 导出 CSV：整学期课程，表头通用，Excel / WPS 都能吃 */
    private void exportCsv() {
        List<KbEngine.Course> all = semesterCourses();
        if (all.isEmpty() && lastKb != null) all = lastKb.courses;
        if (all.isEmpty()) {
            Toast.makeText(this, "当前课表没有课程可导出", Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            String csv = KbCsv.export(all);
            File dir = new File(getCacheDir(), "share");
            dir.mkdirs();
            File f = new File(dir, "kb.csv");
            FileOutputStream fos = new FileOutputStream(f);
            // 带 BOM，Excel 直接双击不会乱码
            fos.write(new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF});
            fos.write(csv.getBytes("UTF-8"));
            fos.flush();
            fos.close();

            Intent it = new Intent(Intent.ACTION_SEND);
            it.setType("text/csv");
            it.putExtra(Intent.EXTRA_STREAM, Uri.parse("content://com.gzist.kebiao.share/kb.csv"));
            it.putExtra(Intent.EXTRA_SUBJECT, pname(pid()) + " 课表.csv");
            it.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(it, "导出课表 CSV"));
        } catch (Exception e) {
            Toast.makeText(this, "导出失败：" + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    /** 导出原生 xlsx：Excel / WPS 按表格直接读，不依赖 CSV 转码 */
    private void exportXlsx() {
        List<KbEngine.Course> all = semesterCourses();
        if (all.isEmpty() && lastKb != null) all = lastKb.courses;
        if (all.isEmpty()) {
            Toast.makeText(this, "当前课表没有课程可导出", Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            byte[] bytes = KbXlsx.write(all);
            File dir = new File(getCacheDir(), "share");
            dir.mkdirs();
            File f = new File(dir, "kb.xlsx");
            FileOutputStream fos = new FileOutputStream(f);
            fos.write(bytes);
            fos.flush();
            fos.close();

            Intent it = new Intent(Intent.ACTION_SEND);
            it.setType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
            it.putExtra(Intent.EXTRA_STREAM, Uri.parse("content://com.gzist.kebiao.share/kb.xlsx"));
            it.putExtra(Intent.EXTRA_SUBJECT, pname(pid()) + " 课表.xlsx");
            it.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(it, "导出课表 Excel"));
        } catch (Exception e) {
            Toast.makeText(this, "导出失败：" + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private byte[] readBytes(android.net.Uri uri) throws Exception {
        java.io.InputStream in = getContentResolver().openInputStream(uri);
        if (in == null) throw new Exception("无法读取文件");
        java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
        in.close();
        return bo.toByteArray();
    }

    private void importCsv() {
        try {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("*/*");
            startActivityForResult(i, REQ_CSV_IMPORT);
        } catch (Exception e) {
            Toast.makeText(this, "当前系统没有文件选择器，无法导入", Toast.LENGTH_SHORT).show();
        }
    }

    /** 把解析出的课程落成一份新档案：不动现有课表，导入错了直接删掉即可 */
    private void applyCsv(List<KbEngine.Course> list, String name) {
        String user = pidUser(pid());
        if (user.isEmpty()) {
            JSONArray acc = getAccounts();
            if (acc.length() > 0) user = acc.optJSONObject(0).optString("u");
        }
        if (user.isEmpty()) {
            Toast.makeText(this, "请先扫码登录一个账号，再导入课表", Toast.LENGTH_LONG).show();
            return;
        }
        String id = createProfile(user, name);
        prefs.edit().putString("active_profile", id).putString("active_user", user).apply();

        KbEngine.ScheduleResult r = new KbEngine.ScheduleResult();
        r.week = Math.max(1, KbEngine.currentWeek());
        r.courses = list;
        r.termCourses = list;      // showSchedule 会顺手写入 term_<id>，导出日历也能用
        showSchedule(r);
        Toast.makeText(this, "已导入 " + list.size() + " 门课程", Toast.LENGTH_LONG).show();
    }

    /** 导入前先给个摘要，避免选错文件就覆盖 */
    private String backupSummary(String json) {
        try {
            JSONObject r = new JSONObject(json);
            JSONArray ps = r.optJSONArray("profiles");
            long at = r.optLong("exportedAt", 0);
            String when = at <= 0 ? "未知时间"
                    : android.text.format.DateFormat.format("yyyy-MM-dd HH:mm", at).toString();
            int cache = 0;
            JSONObject data = r.optJSONObject("data");
            if (data != null) {
                java.util.Iterator<String> it = data.keys();
                while (it.hasNext()) {
                    if (it.next().startsWith("cache_")) cache++;
                }
            }
            return "备份时间：" + when + "\n课表：" + (ps == null ? 0 : ps.length())
                    + " 份 · 缓存：" + cache + " 条";
        } catch (Exception e) {
            return "备份文件";
        }
    }

    private void applyImport(String json, boolean merge) {
        try {
            int[] r = BackupIO.importJson(this, json, merge);
            migrateProfiles();
            Toast.makeText(this, "已导入 " + r[0] + " 份课表", Toast.LENGTH_LONG).show();
            homeWeek = 0;
            showWeek = 0;
            autoStart();
        } catch (Exception e) {
            Toast.makeText(this, "导入失败：" + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    /** 分组卡片：小标题 + 圆角卡片容器 */
    private LinearLayout addGroup(LinearLayout panel, String title) {
        final TextView head = sectionTitle(title + "  ▾");
        panel.addView(head);
        final LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Theme.card());
        bg.setCornerRadius(dp(12));
        box.setBackground(bg);
        box.setPadding(dp(12), dp(2), dp(12), dp(2));
        panel.addView(box);
        // 点小标题折叠/展开这一组，面板太长时可以先把不看的收起来
        head.setMinimumHeight(dp(40));
        head.setOnClickListener(v -> {
            boolean show = box.getVisibility() != View.VISIBLE;
            box.setVisibility(show ? View.VISIBLE : View.GONE);
            head.setText(title + (show ? "  ▾" : "  ▸"));
        });
        ripple(head);
        return box;
    }

    /** 卡片内加一行，行间自动补分隔线 */
    private void addRow(LinearLayout box, View row) {
        if (box.getChildCount() > 0) {
            View line = new View(this);
            line.setBackgroundColor((Theme.faint() & 0x00FFFFFF) | 0x1F000000);
            box.addView(line, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, 1));
        }
        box.addView(row);
    }

    /** 课表口令二级菜单 */
    private void showCodeDialog() {
        int n = getImports().length();
        String[] items = {"导入课表口令",
                n > 0 ? "查看已导入（" + n + " 份）" : "查看已导入（暂无）"};
        new AlertDialog.Builder(this, Theme.dialogStyle())
                .setTitle("课表口令")
                .setItems(items, (d, which) -> {
                    if (which == 0) importCode();
                    else showImports();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 通知权限是否已授予 */
    private boolean notifGranted() {
        if (Build.VERSION.SDK_INT >= 33) {
            return checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                    == PackageManager.PERMISSION_GRANTED;
        }
        return true;
    }

    /** 分组小标题 */
    private TextView sectionTitle(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(12);
        tv.setTextColor(Theme.faint());
        tv.setLetterSpacing(0.06f);
        tv.setPadding(dp(4), dp(16), 0, dp(4));
        return tv;
    }

    /** 行点击反馈（系统 selectableItemBackground） */
    private void ripple(View v) {
        android.util.TypedValue tv = new android.util.TypedValue();
        if (getTheme().resolveAttribute(android.R.attr.selectableItemBackground, tv, true)) {
            v.setBackgroundResource(tv.resourceId);
        }
    }

    /** 可点击的功能行：标题 + 说明 + 右侧箭头 */
    private LinearLayout actionRow(String title, String desc, View.OnClickListener l) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(46));
        row.setPadding(dp(2), dp(9), 0, dp(9));

        LinearLayout txt = new LinearLayout(this);
        txt.setOrientation(LinearLayout.VERTICAL);
        TextView t = new TextView(this);
        t.setText(title);
        t.setTextSize(15);
        t.setTextColor(Theme.text());
        txt.addView(t);
        if (desc != null && !desc.isEmpty()) {
            TextView d = new TextView(this);
            d.setText(desc);
            d.setTextSize(11);
            d.setTextColor(Theme.faint());
            d.setPadding(0, dp(2), 0, 0);
            txt.addView(d);
        }
        row.addView(txt, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        TextView arrow = new TextView(this);
        arrow.setText("›");
        arrow.setTextSize(18);
        arrow.setTextColor(Theme.faint());
        row.addView(arrow);
        row.setOnClickListener(l);
        ripple(row);
        return row;
    }

    /** 开关行：标题 + 说明 + 右侧 Switch */
    private LinearLayout switchRow(String title, String desc, boolean checked,
                                   android.widget.CompoundButton.OnCheckedChangeListener l) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(46));
        row.setPadding(dp(2), dp(6), 0, dp(6));

        LinearLayout txt = new LinearLayout(this);
        txt.setOrientation(LinearLayout.VERTICAL);
        TextView t = new TextView(this);
        t.setText(title);
        t.setTextSize(15);
        t.setTextColor(Theme.text());
        txt.addView(t);
        if (desc != null && !desc.isEmpty()) {
            TextView d = new TextView(this);
            d.setText(desc);
            d.setTextSize(11);
            d.setTextColor(Theme.faint());
            d.setPadding(0, dp(2), 0, 0);
            txt.addView(d);
        }
        row.addView(txt, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1));

        android.widget.Switch sw = new android.widget.Switch(this);
        sw.setChecked(checked);
        sw.setOnCheckedChangeListener(l);
        row.addView(sw);
        return row;
    }

    /** 分享 / 导出二级菜单 */
    private void showShareDialog() {
        String[] items = {"分享课表图片", "导出日历（.ics）"};
        new AlertDialog.Builder(this, Theme.dialogStyle())
                .setTitle("分享 / 导出")
                .setItems(items, (d, which) -> {
                    if (which == 0) shareSchedule();
                    else exportIcs();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 学习数据二级菜单 */
    private void showDataDialog() {
        String[] items = {"课程统计（每门课课时）", "学期热力图（" + maxWeek() + " 周 × 7 天）",
                "每周课时曲线", "学期进度倒计时"};
        new AlertDialog.Builder(this, Theme.dialogStyle())
                .setTitle("学习数据")
                .setItems(items, (d, which) -> {
                    if (which == 0) showStats();
                    else if (which == 1) showHeatmap();
                    else if (which == 2) showCurve();
                    else showProgress();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 周次选择弹窗（1~整学期最大周，选中即加载） */
    private void showWeekPicker() {
        if (showWeek <= 0) return;
        String[] items = new String[maxWeek()];
        for (int i = 0; i < maxWeek(); i++) items[i] = "第" + (i + 1) + "周";
        new AlertDialog.Builder(this, Theme.dialogStyle())
                .setTitle("选择周次")
                .setSingleChoiceItems(items, showWeek - 1, (dlg, which) -> {
                    dlg.dismiss();
                    if (which + 1 != showWeek) loadWeek(which + 1, false);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    // ==================== 引擎回调 ====================

    @Override
    public void onStatus(String msg) {
        mainHandler.post(() -> tvStatus.setText(msg));
    }

    @Override
    public void onQrReady(android.graphics.Bitmap bmp) {
        mainHandler.post(() -> {
            loginPanel.setVisibility(View.VISIBLE);
            ivQr.setImageBitmap(bmp);
            qrShareUrl = engine.getQrShareUrl();
            qrPngBytes = engine.getQrPng();
            btnShareQr.setEnabled(true);
            btnSaveQr.setEnabled(true);
            btnLogin.setEnabled(true);
            tvLoginHint.setText("同一台手机：点「保存图片」→ 企业微信「扫一扫 → 相册」选这张图；\n另一台设备：直接扫屏幕。码过期会自动换新");
            tvStatus.setText("等待扫码...");
        });
    }

    @Override
    public void onSuccess(KbEngine.ScheduleResult result) {
        mainHandler.post(() -> {
            qrLoading = false;
            btnLogin.setEnabled(true);
            btnShareQr.setEnabled(false);
            btnSaveQr.setEnabled(false);
            // 扫码登录不碰密码；账号(学号)由教务响应里的 xsxx.XH 得到
            String user = result.xh == null ? "" : result.xh.trim();
            if (user.isEmpty()) user = prefs.getString("active_user", "");
            // 记下本次可用的公网出口 IP，下次启动直接复用（省一次取 IP 的等待）
            String usedIp = QrLogin.getClientIp();
            if (!usedIp.isEmpty()) prefs.edit().putString("client_ip", usedIp).apply();
            if (!user.isEmpty()) {
                saveAccount(user, "", new JSONObject(engine.getJwCookies()).toString());
                saveCasSession(user);      // 留一份 CAS 会话，下次失效时静默续期
                // 首次登录的账号自动建一份默认课表；已有档案则沿用当前选择
                migrateProfiles();
                String cur = prefs.getString("active_profile", "");
                if (cur.isEmpty() || findProfile(cur) == null) {
                    JSONArray ps = getProfiles();
                    boolean has = false;
                    for (int i = 0; i < ps.length(); i++) {
                        JSONObject p = ps.optJSONObject(i);
                        if (p != null && user.equals(p.optString("u"))) { has = true; break; }
                    }
                    if (!has) createProfile(user, "");
                    prefs.edit().putString("active_profile", user).apply();
                }
                prefs.edit().putString("active_user", user).apply();
            }
            setHomeWeek(pid(), result.week);
            showSchedule(result);
        });
    }

    @Override
    public void onError(String msg) {
        Diag.log("失败: " + msg);
        mainHandler.post(() -> {
            qrLoading = false;
            btnLogin.setEnabled(true);
            btnShareQr.setEnabled(false);
            btnSaveQr.setEnabled(false);
            // 失败时收起切周动画状态，避免面板停在半位移/半透明
            slideInDir = 0;
            schedulePanel.setTranslationX(0);
            schedulePanel.setAlpha(1f);
            if (schedulePanel.getVisibility() != View.VISIBLE) {
                loginPanel.setVisibility(View.VISIBLE);
                tvLoginHint.setText("扫码登录失败，点下方按钮重新生成二维码");
            }
            // 状态栏持久保留错误（Toast 一闪而过）；已有课表时明确提示数据可能过期
            String hint = schedulePanel.getVisibility() == View.VISIBLE ? "（当前显示旧数据）" : "";
            tvStatus.setText("出错: " + msg + hint);
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
        });
    }

    // ==================== 课表渲染（WakeUp 风格） ====================

    /** 记录「教务本周」并持久化到当前课表档案，缓存启动时可恢复 */
    private void setHomeWeek(String profileId, int week) {
        if (week <= 0) return;
        homeWeek = week;
        if (profileId != null && !profileId.isEmpty()) {
            prefs.edit().putInt("home_week_" + profileId, week).apply();
        }
    }

    private void showSchedule(KbEngine.ScheduleResult res) {
        showWeek = res.week;
        lastKb = res;
        // 教务响应反推出的学期起始日优先落地，mondayOf/提醒/进度即刻生效
        // 注意：saveSemStart 会清理 home_week_ 等对齐数据，必须在其后恢复本周周次
        final String id = pid();
        if (res.semStartMs > 0) KbEngine.saveSemStart(this, res.semStartMs);
        if (homeWeek > 0) setHomeWeek(id, homeWeek);
        // 周次上限取整学期课程 zcd 的最大周：17 周有课就能切到 17 周，
        // 不再用 res.week（教务自动匹配的当前周）把上限锁死；旧版 max_week_ 一并清掉
        if (res.termCourses != null && !res.termCourses.isEmpty()) {
            int limit = termMaxWeek(res.termCourses);
            if (limit < 1) limit = Math.max(1, KbEngine.currentWeek());
            if (limit < res.week) limit = res.week;   // 教务自动匹配的当前周必须可达
            if (limit > 30) limit = 30;
            prefs.edit().putInt("week_limit_" + id, limit)
                    .remove("max_week_" + id).apply();
        } else if (prefs.getInt("week_limit_" + id, 0) <= 0) {
            limitFromTermCache();   // 读按周缓存时也先从整学期缓存恢复上限
        }
        loginPanel.setVisibility(View.GONE);
        String user = pidUser(id);
        if (!user.isEmpty()) {
            tvAccount.setText(accountTitle(user) + "　");
            tvAccount.setVisibility(View.VISIBLE);
        }
        tvStatus.setText("第" + res.week + "周 · "
                + new SimpleDateFormat("MM-dd HH:mm", Locale.US).format(new Date()) + " 同步");
        buildSchedule(res);
        schedulePanel.setVisibility(View.VISIBLE);
        playWeekEnter();
        // 写入本地缓存（下次打开秒显）
        try {
            JSONObject cj = new JSONObject();
            cj.put("time", new SimpleDateFormat("MM-dd HH:mm", Locale.US).format(new Date()));
            cj.put("data", engine.toJson(res));
            long now = System.currentTimeMillis();
            prefs.edit()
                    .putString("cache_" + id, cj.toString())
                    .putLong("last_fetch_" + id, now)
                    .putString("cache_" + id + "_" + res.week, cj.toString())
                    .putLong("last_fetch_" + id + "_" + res.week, now)
                    .apply();
            // 整学期课程：存一份供导出日历，同时按 zcd 拆成 1~整学期最大周全部写进缓存，
            // 之后切周 / 断网打开都直接读缓存，不再请求教务
            if (res.termCourses != null && !res.termCourses.isEmpty()) {
                KbEngine.ScheduleResult t = new KbEngine.ScheduleResult();
                t.week = res.week;
                t.courses = res.termCourses;
                SharedPreferences.Editor we = prefs.edit();
                we.putString("term_" + id, engine.toJson(t).toString());
                for (int w = 1; w <= maxWeek(); w++) {
                    KbEngine.ScheduleResult wr = new KbEngine.ScheduleResult();
                    wr.week = w;
                    wr.semStartMs = res.semStartMs;
                    wr.courses = KbEngine.coursesInWeek(res.termCourses, w);
                    JSONObject wj = new JSONObject();
                    wj.put("time", cj.optString("time", ""));
                    wj.put("data", engine.toJson(wr));
                    we.putString("cache_" + id + "_" + w, wj.toString());
                    we.putLong("last_fetch_" + id + "_" + w, now);
                }
                we.apply();
            }
        } catch (Exception ignored) {
        }
        // 桌面小组件跟随最新缓存刷新（纯本地读缓存，不发请求）
        KbWidgetProvider.refreshAll(this);
        // 排定课前提醒（仅教务本周，浏览其他周不打乱）
        if (homeWeek > 0 && res.week == homeWeek) scheduleReminders(res);
        // 首次成功显示课表后: 说明提醒功能并请求通知权限
        maybeAskReminderPermission();
        // Android 16+：流体云/实时活动需要额外的 promoted 权限（独立于通知权限）
        maybeAskPromotedPermission();
        // 长按图标的快捷方式（分享 / 学习数据 / 口令）在此刻才弹出，此时数据已就绪
        runShortcut();
        // 从桌面组件点进来：直接展开当天的单日视图
        if (pendingDayView) {
            pendingDayView = false;
            showDayView();
        }
    }

    /** 课前提醒说明 + 通知权限申请（只问一次） */
    private void maybeAskReminderPermission() {
        if (prefs.getBoolean("reminder_asked", false)) return;
        // 已授权过的不再打扰
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                == PackageManager.PERMISSION_GRANTED) {
            prefs.edit().putBoolean("reminder_asked", true).apply();
            return;
        }
        prefs.edit().putBoolean("reminder_asked", true).apply();
        new AlertDialog.Builder(this, Theme.dialogStyle())
                .setTitle("课前提醒")
                .setMessage("App 会在每节课开始前 " + REMIND_MIN
                        + " 分钟发送一条系统通知，内容包括课程名、上课时间和地点。\n\n"
                        + "提醒完全在本地运行：不需要联网、没有后台服务、不会上传任何数据。\n\n"
                        + "要使用此功能，请在下一步允许通知权限；选择「暂不」则不提醒。")
                .setPositiveButton("允许通知", (d, w) -> {
                    if (Build.VERSION.SDK_INT >= 33) {
                        requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 1);
                    }
                })
                .setNegativeButton("暂不", (d, w) ->
                        Toast.makeText(this, "可稍后在系统设置中开启通知", Toast.LENGTH_SHORT).show())
                .show();
    }

    /** Android 16+：申请流体云/实时活动提升权限（POST_PROMOTED_NOTIFICATIONS） */
    private void maybeAskPromotedPermission() {
        if (Build.VERSION.SDK_INT < 36) return;
        if (checkSelfPermission("android.permission.POST_PROMOTED_NOTIFICATIONS")
                == PackageManager.PERMISSION_GRANTED) return;
        if (prefs.getBoolean("promoted_asked", false)) return;
        prefs.edit().putBoolean("promoted_asked", true).apply();
        requestPermissions(
                new String[]{"android.permission.POST_PROMOTED_NOTIFICATIONS"}, 2);
    }

    private void buildSchedule(KbEngine.ScheduleResult res) {
        schedulePanel.removeAllViews();

        int totalW = getResources().getDisplayMetrics().widthPixels - dp(20);
        int timeW = dp(38);
        int dayW = (totalW - timeW) / 7;
        // 行高按屏幕剩余高度动态算：让 1~N_PERIOD 节一屏全显示，卡片保留完整课程信息
        int screenH = getResources().getDisplayMetrics().heightPixels;
        int chromeH = dp(250);           // 顶栏 + 标题 + 周次条 + 表头 + 底部留白
        int rowH = (screenH - chromeH) / N_PERIOD;
        rowH = Math.max(dp(38), Math.min(dp(72), rowH));
        // 折叠无课节次会让切周时网格高度忽高忽低，固定显示全时段更稳
        int minP = 1, maxP = N_PERIOD;
        boolean emptyWeek = res.courses.isEmpty();
        final int baseP = minP;

        Calendar monday = mondayOf(res.week);

        // 标题：课表名（WakeUp 式），点一下选周
        TextView title = new TextView(this);
        title.setText("课表 ▾");
        title.setTextSize(20);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(Theme.text());
        title.setGravity(Gravity.CENTER);
        title.setPadding(0, dp(4), 0, dp(4));
        ripple(title);
        title.setOnClickListener(v -> showWeekPicker());
        schedulePanel.addView(title);

        // 日期范围
        Calendar sunday = (Calendar) monday.clone();
        sunday.add(Calendar.DAY_OF_YEAR, 6);
        String range = monday.get(Calendar.YEAR) + "/" + (monday.get(Calendar.MONTH) + 1) + "/"
                + monday.get(Calendar.DAY_OF_MONTH) + " - " + (sunday.get(Calendar.MONTH) + 1)
                + "/" + sunday.get(Calendar.DAY_OF_MONTH);
        TextView sub = new TextView(this);
        sub.setText("第 " + res.week + " 周 · " + range);
        sub.setTextSize(12);
        sub.setTextColor(Theme.sub());
        sub.setGravity(Gravity.CENTER);
        sub.setPadding(0, 0, 0, dp(6));
        // 长按标题同样可切换账号（保留）
        sub.setOnLongClickListener(v -> {
            switchAccount();
            return true;
        });
        schedulePanel.addView(sub);

        // ---- 周次条：1~整学期最大周横向列表，当前周高亮，教务本周带圆点 ----
        schedulePanel.addView(buildWeekStrip(res.week));

        // ---- 表头：月 | 一~日 + 日期 ----
        FrameLayout header = new FrameLayout(this);
        schedulePanel.addView(header, new LinearLayout.LayoutParams(totalW, dp(46)));

        TextView tvMonth = new TextView(this);
        tvMonth.setText((monday.get(Calendar.MONTH) + 1) + "\n月");
        tvMonth.setTextSize(11);
        tvMonth.setGravity(Gravity.CENTER);
        tvMonth.setTextColor(Theme.label());
        addAbs(header, tvMonth, 0, 0, timeW, dp(46));

        Calendar today = Calendar.getInstance();
        for (int i = 0; i < 7; i++) {
            Calendar day = (Calendar) monday.clone();
            day.add(Calendar.DAY_OF_YEAR, i);
            int x = timeW + i * dayW;
            // 今天高亮：直接按日期判断，与周次编号无关
            boolean isToday = day.get(Calendar.DAY_OF_YEAR) == today.get(Calendar.DAY_OF_YEAR)
                    && day.get(Calendar.YEAR) == today.get(Calendar.YEAR);

            TextView tvCh = new TextView(this);
            tvCh.setText(DAY_CH[i + 1]);
            tvCh.setTextSize(13);
            tvCh.setGravity(Gravity.CENTER);
            tvCh.setTextColor(Theme.label());
            addAbs(header, tvCh, x, dp(2), dayW, dp(20));

            TextView tvDate = new TextView(this);
            tvDate.setText(String.valueOf(day.get(Calendar.DAY_OF_MONTH)));
            tvDate.setTextSize(11);
            tvDate.setGravity(Gravity.CENTER);
            int bw = dp(26);
            if (isToday) {
                GradientDrawable bg = new GradientDrawable();
                bg.setColor(Theme.todayBg());
                bg.setCornerRadius(dp(5));
                tvDate.setBackground(bg);
                tvDate.setTextColor(Theme.onDarkBg());
            } else {
                tvDate.setTextColor(Theme.sub());
            }
            addAbs(header, tvDate, x + (dayW - bw) / 2, dp(24), bw, dp(18));
        }

        // ---- 网格区：时间列 + 课程卡片 ----
        FrameLayout grid = new FrameLayout(this);
        if (emptyWeek) {
            TextView empty = new TextView(this);
            empty.setText("本周暂无课程\n好好休息一下 ☀");
            empty.setTextSize(16);
            empty.setTextColor(Theme.sub());
            empty.setGravity(Gravity.CENTER);
            empty.setLineSpacing(dp(8), 1f);
            addAbs(grid, empty, 0, dp(40), totalW, dp(120));
            schedulePanel.addView(grid, new LinearLayout.LayoutParams(totalW, dp(200)));
            return;   // 空周不渲染空网格
        }
        schedulePanel.addView(grid, new LinearLayout.LayoutParams(totalW, rowH * (maxP - minP + 1)));

        // 网格底图：今日整列淡色 + 节次/星期分隔线（一个 View 画完，不额外增加层级）
        int todayCol = todayColumn(monday);
        addAbs(grid, new GridBackdrop(this, 7, maxP - minP + 1, timeW, dayW, rowH, todayCol),
                0, 0, totalW, rowH * (maxP - minP + 1));

        for (int p = minP; p <= maxP; p++) {
            SpannableStringBuilder ssb = new SpannableStringBuilder();
            ssb.append(String.valueOf(p), new StyleSpan(Typeface.BOLD), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            ssb.setSpan(new ForegroundColorSpan(Theme.periodNum()), 0, ssb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            ssb.setSpan(new RelativeSizeSpan(1.2f), 0, ssb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            int infoStart = ssb.length();
            ssb.append("\n").append(PERIOD_START[p]).append("\n").append(PERIOD_END[p]);
            ssb.setSpan(new ForegroundColorSpan(Theme.timeText()), infoStart, ssb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            ssb.setSpan(new RelativeSizeSpan(0.72f), infoStart, ssb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            TextView tv = new TextView(this);
            tv.setText(ssb);
            tv.setTextSize(11);
            tv.setGravity(Gravity.CENTER_HORIZONTAL | Gravity.TOP);
            tv.setPadding(0, dp(6), 0, 0);
            tv.setSingleLine(false);
            tv.setMaxLines(3);
            addAbs(grid, tv, 0, (p - minP) * rowH, timeW, rowH);
        }

        // 课程名 -> 固定颜色
        int[] palette = Theme.palette();
        Map<String, Integer> colorMap = new LinkedHashMap<>();
        for (KbEngine.Course c : res.courses) {
            if (!colorMap.containsKey(c.name)) {
                colorMap.put(c.name, palette[colorMap.size() % palette.length]);
            }
        }

        for (KbEngine.Course c : res.courses) {
            // 同一天同一节的重叠课程：角标提示"N门"，避免被完全覆盖而不自知
            int overlap = 0;
            for (KbEngine.Course other : res.courses) {
                if (other != c && other.day == c.day
                        && other.start <= c.end && c.start <= other.end) overlap++;
            }
            TextView card = new TextView(this);
            SpannableStringBuilder ssb = new SpannableStringBuilder();
            ssb.append(c.name);
            ssb.setSpan(new StyleSpan(Typeface.BOLD), 0, ssb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            if (overlap > 0) {
                int badgeStart = ssb.length();
                ssb.append(" ×").append(String.valueOf(overlap + 1));
                ssb.setSpan(new StyleSpan(Typeface.BOLD), badgeStart, ssb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                ssb.setSpan(new RelativeSizeSpan(0.8f), badgeStart, ssb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            boolean narrow = dayW < dp(56);
            if (narrow) {
                // 窄列放不下课名 + 校区 + 教室 + 教师：优先露出房号，完整地点点开详情看
                if (!c.room.isEmpty()) {
                    int rs = ssb.length();
                    ssb.append("\n").append(c.room);
                    ssb.setSpan(new StyleSpan(Typeface.BOLD), rs, ssb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    ssb.setSpan(new RelativeSizeSpan(0.92f), rs, ssb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                }
            } else {
                StringBuilder info = new StringBuilder("@");
                if (!c.campus.isEmpty()) info.append(c.campus);
                if (!c.room.isEmpty()) {
                    if (!c.campus.isEmpty()) info.append(" ");
                    info.append(c.room);
                }
                int infoStart = ssb.length();
                ssb.append("\n").append(info);
                ssb.setSpan(new RelativeSizeSpan(0.85f), infoStart, ssb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                // 两节以上的卡片空间够，补一行教师，减少点进详情才能看到的信息
                if ((c.end - c.start + 1) >= 2 && !c.teacher.trim().isEmpty()) {
                    int tStart = ssb.length();
                    ssb.append("\n").append(c.teacher.trim());
                    ssb.setSpan(new RelativeSizeSpan(0.76f), tStart, ssb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                }
            }
            card.setText(ssb);
            card.setTextSize(10.5f);
            card.setLineSpacing(0, 0.95f);
            card.setTextColor(Theme.onCard());
            card.setGravity(Gravity.TOP | Gravity.START);
            // 课程信息完整换行显示，不再用省略号截断名称/地点/教师
            card.setMaxLines(20);
            int cpad = dp(4);
            card.setPadding(cpad, cpad, cpad, cpad);
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(colorMap.get(c.name));
            bg.setCornerRadius(dp(6));
            card.setBackground(bg);
            final KbEngine.Course fc = c;
            card.setOnClickListener(v -> {
                card.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                // 按压反馈：临时加亮边框，不覆盖卡片彩色背景
                bg.setStroke(dp(2), Theme.accent());
                card.invalidate();
                mainHandler.postDelayed(() -> {
                    bg.setStroke(0, 0);
                    card.invalidate();
                }, 180);
                showCourseDetail(fc);
            });
            addAbs(grid, card,
                    timeW + (c.day - 1) * dayW + dp(1), (c.start - baseP) * rowH + dp(1),
                    dayW - dp(2), (c.end - c.start + 1) * rowH - dp(2));
        }
    }

    /** 今天在这张课表里是第几列（0~6），不属于本周返回 -1 */
    private int todayColumn(Calendar monday) {
        Calendar today = Calendar.getInstance();
        for (int i = 0; i < 7; i++) {
            Calendar day = (Calendar) monday.clone();
            day.add(Calendar.DAY_OF_YEAR, i);
            if (day.get(Calendar.DAY_OF_YEAR) == today.get(Calendar.DAY_OF_YEAR)
                    && day.get(Calendar.YEAR) == today.get(Calendar.YEAR)) {
                return i;
            }
        }
        return -1;
    }

    /**
     * 周次条：1~整学期最大周横向胶囊，当前周填充、教务本周加圆点。
     * 比弹窗选择更快，也能一眼看到学期进度。
     */
    private View buildWeekStrip(final int current) {
        HorizontalScrollView hs = new HorizontalScrollView(this);
        hs.setHorizontalScrollBarEnabled(false);
        hs.setClipToPadding(false);
        int pad = dp(2);
        hs.setPadding(pad, dp(2), pad, dp(4));

        LinearLayout strip = new LinearLayout(this);
        strip.setOrientation(LinearLayout.HORIZONTAL);
        final int chipW = dp(34);
        final TextView[] chips = new TextView[maxWeek()];

        for (int w = 1; w <= maxWeek(); w++) {
            final int week = w;
            boolean selected = w == current;
            boolean isHome = w == homeWeek;
            TextView chip = new TextView(this);
            chip.setText(isHome && !selected ? w + "·" : String.valueOf(w));
            chip.setTextSize(12);
            chip.setGravity(Gravity.CENTER);
            chip.setSingleLine(true);
            chip.setMinWidth(chipW);
            chip.setPadding(dp(6), dp(5), dp(6), dp(5));
            GradientDrawable bg = new GradientDrawable();
            bg.setCornerRadius(dp(12));
            if (selected) {
                bg.setColor(Theme.todayBg());
                chip.setTextColor(0xFFFFFFFF);
                chip.setTypeface(Typeface.DEFAULT_BOLD);
            } else {
                bg.setColor(0x00000000);
                bg.setStroke(dp(1), isHome ? Theme.accent() : Theme.chipStroke());
                chip.setTextColor(isHome ? Theme.accent() : Theme.sub());
            }
            chip.setBackground(bg);
            chip.setOnClickListener(v -> {
                if (week != showWeek) {
                    chip.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                    loadWeek(week, false);
                }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, dp(28));
            lp.rightMargin = dp(6);
            strip.addView(chip, lp);
            chips[w - 1] = chip;
        }
        hs.addView(strip);
        weekStrip = hs;

        // 渲染后把当前周滚到中间，避免每次都要手动找
        hs.post(() -> {
            TextView cur = chips[Math.max(0, Math.min(maxWeek() - 1, current - 1))];
            int x = cur.getLeft() - (hs.getWidth() - cur.getWidth()) / 2;
            hs.smoothScrollTo(Math.max(0, x), 0);
        });
        return hs;
    }

    private void addAbs(FrameLayout parent, View v, int x, int y, int w, int h) {
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(w, h);
        lp.leftMargin = x;
        lp.topMargin = y;
        parent.addView(v, lp);
    }

    /** 课程详情弹窗 */
    private void showCourseDetail(KbEngine.Course c) {
        String loc = ((c.campus.isEmpty() ? "" : c.campus + " ") + c.room).trim();
        StringBuilder sb = new StringBuilder();
        sb.append("教师：").append(c.teacher.isEmpty() ? "-" : c.teacher).append('\n');
        sb.append("地点：").append(loc.isEmpty() ? "-" : loc).append('\n');
        sb.append("周次：").append(c.zcd.isEmpty() ? "-" : c.zcd).append('\n');
        sb.append("节次：").append(c.jc.isEmpty() ? c.start + "-" + c.end + "节" : c.jc);
        if (!c.xf.isEmpty()) sb.append("\n学分：").append(c.xf);
        if (!c.kclbmc.isEmpty()) sb.append("\n类别：").append(c.kclbmc);
        new AlertDialog.Builder(this, Theme.dialogStyle())
                .setTitle(c.name)
                .setMessage(sb.toString())
                .setPositiveButton("关闭", null)
                .show();
    }

    /** 第 week 周的周一（学期起点 2026-08-31） */
    private Calendar mondayOf(int week) {
        return Reminders.mondayOf(week);
    }

    // ==================== 课前提醒 ====================
    private static final int REMIND_MIN = Reminders.REMIND_MIN;

    /**
     * 排定课前提醒（以及开启时的上课静音）：
     * 教务本周 + 未来两周，未来周用缓存的整学期课程按 zcd 展开，不请求教务。
     * 只在显示教务本周时调用，浏览其他周不会打乱已排的闹钟。
     */
    private void scheduleReminders(KbEngine.ScheduleResult res) {
        // 排提醒会取消/重建数千个 PendingIntent（Binder IPC），必须放后台线程
        // 用档案 ID 而不是学号做命名空间：同一账号的多份课表不会互相覆盖闹钟
        final String user = pid();
        final boolean mute = prefs.getBoolean("auto_mute", false);
        final int week = res.week;
        final List<KbEngine.Course> courses = res.courses;
        final Context app = getApplicationContext();
        executor.execute(() -> Reminders.schedule(app, user, week, courses, mute));
    }

    private Map<String, String> jsonToMap(String json) throws Exception {
        Map<String, String> map = new HashMap<>();
        JSONObject j = new JSONObject(json);
        Iterator<String> it = j.keys();
        while (it.hasNext()) {
            String k = it.next();
            map.put(k, j.optString(k, ""));
        }
        return map;
    }
}

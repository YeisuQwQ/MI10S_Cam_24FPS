package com.yeisu.cam24fps;

import android.util.Range;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 解锁 MIUI 相机在 720P / 1080P / 4K 下录制 24FPS。
 *
 * 实测机型 M2102J2SC / thyme / MIUI14 / 相机 4.5.002940.0
 *
 * 四道卡点（全部在 Java 层）：
 *  1. ComponentConfigVideoSubFPS.initAllItem() 里 24fps 只在 isSupport8K() 成立时
 *     才加入候选列表，其余分辨率被 filterSupprotedItems() 置 mIsDisabled=true（界面灰掉）。
 *  2. checkValueValid() 拒绝 24；reset() 还会把 pref_video_sub_fps_key 直接删掉。
 *  3. reInit() 里只要 SubQuality.isForceQuality() 为真，就会把 mForceValue 设为 {"30"}，
 *     之后 getComponentValue() 无条件返回 30 —— 所以点完 24 会立刻跳回 30。
 *     触发 isForceQuality() 的开关：超级防抖、自动变焦、AI 增强视频、VHDR、美颜、PRO-LOG。
 *  4. 真正决定拍摄帧率的是 CameraConfigManager 下发的 AE fps range，非 8K 固定 [30,30]。
 *
 * 处理方式：
 *  - reInit 之后清掉 mForceValue，让 getComponentValue 走正常分支读到真实偏好值；
 *  - 把 24 项恢复可点并排到最前，进程内首次进入录像时自动选一次 24；
 *  - 只在当前选中值确实是 24 时，把 AE fps range 改写成 [24,24]。
 *
 * 注意：编码器 / MediaRecorder 的帧率必须保持 30 不动，改它会因帧率声明与实际帧间隔
 * 不一致让 MPEG4Writer 报 malformed，录像直接失败（stop failed: -1007）。
 */
public class MainHook implements IXposedHookLoadPackage {

    private static final String TAG = "Cam24fps";
    private static final String PKG_CAMERA = "com.android.camera";
    private static final String CLS_SUBFPS = "com.android.camera.data.data.config.ComponentConfigVideoSubFPS";
    private static final String CLS_SUBQUALITY = "com.android.camera.data.data.config.ComponentConfigVideoSubQuality";
    private static final String CLS_ITEM = "com.android.camera.data.data.ComponentDataItem";
    private static final String CLS_CONFIG_MGR = "com.android.camera2.CameraConfigManager";

    private static final int RES_ICON_24 = 2131231341;
    private static final int RES_TITLE_24 = 2131888291;

    private static final String QUALITY_8K = "3001";

    private static volatile String sQuality = null;
    private static volatile String sSelectedFps = null;

    /**
     * 用户期望的帧率，持久化在模块自己的 SharedPreferences 里。
     * 相机自己会把 pref 刷回 30，所以不靠写 pref，而是在读取时直接覆盖成这个值；
     * 这样进出相册、切换模式、重启相机都能保持，也不会产生写入循环。
     */
    private static volatile String sDesiredFps = "24";
    private static volatile android.content.SharedPreferences sPrefs = null;
    private static volatile boolean sPrefsLoaded = false;
    private static final String PREF_NAME = "cam24fps";
    private static final String PREF_KEY_FPS = "desired_fps";

    /** 每次 reInit 的时间，用来区分「相机初始化时的回写」和「用户主动改选」 */
    private static volatile long sLastInitAt = 0L;
    private static final long INIT_SETTLE_MS = 2000L;

    private static volatile boolean sEnabled = true;

    /** 专业视频当前曝光时间值（41666666 表示 1/24） */
    private static volatile String sEtValue = null;

    /** 诊断用：上一次打印过的 getComponentValue 结果 */
    private static volatile String sLoggedGet = "";

    /** 最后一次抬手位置，用于判断是否点在帧率行（面板里 24/30/60 那一排） */
    private static volatile long sTouchAt = 0L;
    private static volatile float sTouchY = -1f;
    private static final float FPS_ROW_TOP = 330f;
    private static final float FPS_ROW_BOTTOM = 445f;

    private static boolean getPropBool(String key, boolean def) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            String v = (String) XposedHelpers.callStaticMethod(sp, "get", key, def ? "1" : "0");
            return "1".equals(v) || "true".equalsIgnoreCase(v);
        } catch (Throwable t) {
            return def;
        }
    }

    private static void refreshFlags() {
        sEnabled = getPropBool("persist.cam24.enable", true);
    }

    /**
     * 惰性获取偏好：handleLoadPackage 阶段 Application 往往还没创建，
     * 那时读不到；等真正用到时再取一次。
     */
    private static android.content.SharedPreferences prefs() {
        if (sPrefsLoaded) {
            return sPrefs;
        }
        try {
            android.app.Application app = android.app.AndroidAppHelper.currentApplication();
            if (app == null) {
                return null;
            }
            android.content.SharedPreferences sp =
                    app.getSharedPreferences(PREF_NAME, android.content.Context.MODE_PRIVATE);
            String v = sp.getString(PREF_KEY_FPS, "24");
            if (isKnownFps(v)) {
                sDesiredFps = v;
            }
            sPrefs = sp;
            sPrefsLoaded = true;
            log("restored fps = " + sDesiredFps);
        } catch (Throwable t) {
            log("prefs init failed: " + t);
        }
        return sPrefs;
    }

    private static void loadDesiredFps(ClassLoader cl) {
        prefs();
    }

    private static void saveDesiredFps(String v) {
        try {
            android.content.SharedPreferences sp = prefs();
            if (sp == null) {
                log("save skipped, prefs null");
                return;
            }
            sp.edit().putString(PREF_KEY_FPS, v).apply();
            log("saved fps = " + v);
        } catch (Throwable t) {
            log("save prefs failed: " + t);
        }
    }

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!PKG_CAMERA.equals(lpparam.packageName)) {
            return;
        }
        refreshFlags();
        loadDesiredFps(lpparam.classLoader);
        log("loaded, enabled=" + sEnabled + " desired=" + sDesiredFps);
        ClassLoader cl = lpparam.classLoader;

        try {
            final Class<?> cls = XposedHelpers.findClass(CLS_SUBFPS, cl);

            // 放行 24fps
            XposedBridge.hookAllMethods(cls, "checkValueValid", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    Object v = param.args.length > 1 ? param.args[1] : null;
                    if ("24".equals(v)) {
                        param.setResult(Boolean.TRUE);
                    }
                }
            });

            // 读值时直接返回用户期望的帧率（相机会把内部值刷回 30，覆盖读值才不会跳）
            XposedBridge.hookAllMethods(cls, "getComponentValue", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    prefs();
                    if (sEnabled && !QUALITY_8K.equals(sQuality) && isKnownFps(sDesiredFps)) {
                        Object orig = param.getResult();
                        if (!sDesiredFps.equals(orig)) {
                            param.setResult(sDesiredFps);
                        }
                        sSelectedFps = sDesiredFps;
                        if (!sLoggedGet.equals("24")) {
                            sLoggedGet = "24";
                            log("getComponentValue forced 24 (was " + orig + ")");
                        }
                        return;
                    }
                    Object v = param.getResult();
                    if (v instanceof String && isKnownFps((String) v) && !v.equals(sSelectedFps)) {
                        sSelectedFps = (String) v;
                        log("fps value = " + v);
                    }
                }
            });

            XposedBridge.hookAllMethods(cls, "setComponentValue", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    Object v = param.args.length > 1 ? param.args[1] : null;
                    if (!(v instanceof String) || !isKnownFps((String) v)) {
                        return;
                    }
                    // 只认真正的界面点击：相机在初始化 / 从相册返回时会自己把值写回 30，
                    // 用时间窗判断不可靠（相册停留久了窗口就过期），改为看调用栈。
                    if (!isFromUserInput()) {
                        if (!v.equals(sDesiredFps)) {
                            log("ignore system write " + v);
                        }
                        return;
                    }
                    if (!v.equals(sDesiredFps)) {
                        sDesiredFps = (String) v;
                        saveDesiredFps((String) v);
                        log("user chose " + v);
                    }
                    sSelectedFps = (String) v;
                }
            });

            XposedBridge.hookAllMethods(cls, "reInit", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        onVideoInit(param.thisObject, (Integer) param.args[0]);
                    } catch (Throwable t) {
                        log("reInit patch failed: " + t);
                    }
                }
            });
        } catch (Throwable t) {
            log("subfps hook failed: " + t);
        }

        // 记录当前画质，用于跳过 8K
        try {
            final Class<?> clsQ = XposedHelpers.findClass(CLS_SUBQUALITY, cl);
            XposedBridge.hookAllMethods(clsQ, "getComponentValue", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    Object v = param.getResult();
                    if (v instanceof String && !v.equals(sQuality)) {
                        sQuality = (String) v;
                        log("quality = " + sQuality);
                    }
                }
            });
        } catch (Throwable t) {
            log("quality hook failed: " + t);
        }

        // 改写 AE 目标帧率区间
        try {
            final Class<?> ccm = XposedHelpers.findClass(CLS_CONFIG_MGR, cl);
            XC_MethodHook fpsRangeHook = new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    refreshFlags();
                    if (!sEnabled || QUALITY_8K.equals(sQuality)) {
                        return;
                    }
                    // 以当前界面上选中的帧率为准；只有还读不到选中值时才用
                    // 「快门是 1/24」作兜底（1/24 需要 24fps 才合法）
                    boolean want24 = "24".equals(sSelectedFps)
                            || (sSelectedFps == null && ET_24_VALUE.equals(sEtValue));
                    if (!want24) {
                        return;
                    }
                    if (param.args.length < 1 || !(param.args[0] instanceof Range)) {
                        return;
                    }
                    @SuppressWarnings("unchecked")
                    Range<Integer> cur = (Range<Integer>) param.args[0];
                    if (Integer.valueOf(24).equals(cur.getLower())
                            && Integer.valueOf(24).equals(cur.getUpper())) {
                        return;
                    }
                    param.args[0] = new Range<Integer>(24, 24);
                    log("fpsRange " + cur + " -> [24,24]");
                }
            };
            XposedBridge.hookAllMethods(ccm, "setFpsRange", fpsRangeHook);
            XposedBridge.hookAllMethods(ccm, "setVideoFpsRange", fpsRangeHook);
            log("fps range hook installed");
        } catch (Throwable t) {
            log("config mgr hook failed: " + t);
        }

        installShutterHook(cl);
        installPrefHook(cl);
        installTouchProbe(cl);
    }

    /**
     * 最底层兜底：任何地方直接读 "pref_video_sub_fps_key" 都返回用户期望值。
     * 有些 UI / 逻辑不经过 ComponentConfigVideoSubFPS.getComponentValue()，
     * 而是直接拿 pref，只覆盖组件会漏掉这些路径（例如从相册返回后重新初始化）。
     */
    private static void installPrefHook(ClassLoader cl) {
        // 1) CameraSettings.getString —— 专业模式顶部小控件（分辨率/帧率）都从这里读
        try {
            final Class<?> cs = XposedHelpers.findClass("com.android.camera.CameraSettings", cl);
            XposedBridge.hookAllMethods(cs, "getString", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (forceFpsRead(param)) {
                        log("CameraSettings.getString fps -> " + sDesiredFps);
                    }
                }
            });
            log("pref hook installed on CameraSettings");
        } catch (Throwable t) {
            log("CameraSettings hook failed: " + t);
        }

        String[] candidates = {
                "com.android.camera.data.data.DataItemBase",
                "com.android.camera.data.data.DataItemConfig"
        };
        for (String name : candidates) {
            try {
                final Class<?> c = XposedHelpers.findClass(name, cl);
                XposedBridge.hookAllMethods(c, "getString", new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        if (forceFpsRead(param)) {
                            log("DataItemBase.getString fps -> " + sDesiredFps);
                        }
                    }
                });
                log("pref hook installed on " + name);
            } catch (Throwable t) {
                log("pref hook skip " + name + ": " + t);
            }
        }
    }

    /** 记录抬手坐标，用来区分"用户点了帧率按钮"和"相机内部回写" */
    private static void installTouchProbe(ClassLoader cl) {
        try {
            final Class<?> view = XposedHelpers.findClass("android.view.View", cl);
            XposedBridge.hookAllMethods(view, "onTouchEvent", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        Object ev = param.args.length > 0 ? param.args[0] : null;
                        if (ev == null) {
                            return;
                        }
                        Object action = XposedHelpers.callMethod(ev, "getAction");
                        if (action instanceof Integer && (Integer) action == 1) {
                            Object y = XposedHelpers.callMethod(ev, "getRawY");
                            if (y instanceof Float) {
                                sTouchY = (Float) y;
                                sTouchAt = System.currentTimeMillis();
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
            log("touch probe installed");
        } catch (Throwable t) {
            log("touch probe failed: " + t);
        }
    }

    /** 命中 pref_video_sub_fps_key 的读取时直接改写返回值 */
    private static boolean forceFpsRead(XC_MethodHook.MethodHookParam param) {
        if (!sEnabled || QUALITY_8K.equals(sQuality) || !isKnownFps(sDesiredFps)) {
            return false;
        }
        Object k = param.args.length > 0 ? param.args[0] : null;
        if (!(k instanceof String) || !"pref_video_sub_fps_key".equals(k)) {
            return false;
        }
        param.setResult(sDesiredFps);
        return true;
    }

    // ================= 专业视频 1/24 快门 =================

    private static final String CLS_ET = "com.android.camera.data.data.config.ComponentManuallyET";
    private static final int FAKE_RES_ID = 0x7F1FFFFF;
    private static final String ET_24_VALUE = "41666666";
    private static final int MODE_PRO_VIDEO = 180;

    private static void installShutterHook(ClassLoader cl) {
        try {
            final Class<?> et = XposedHelpers.findClass(CLS_ET, cl);

            // 1/24 放行校验
            XposedBridge.hookAllMethods(et, "checkValueValid", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    Object v = param.args.length > 1 ? param.args[1] : null;
                    if (ET_24_VALUE.equals(v)) {
                        param.setResult(Boolean.TRUE);
                    }
                }
            });

            // 记录当前曝光时间：1/24 必须配 24fps 才合法（曝光不能超过帧间隔）
            XposedBridge.hookAllMethods(et, "getComponentValue", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    Object v = param.getResult();
                    if (v instanceof String && !v.equals(sEtValue)) {
                        sEtValue = (String) v;
                    }
                }
            });

            // 专业视频重建档位表时插入 1/24
            XposedBridge.hookAllMethods(et, "reInit", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        Object modeObj = param.args[0];
                        if (!(modeObj instanceof Integer) || (Integer) modeObj != MODE_PRO_VIDEO) {
                            return;
                        }
                        insertEt24(param.thisObject, et);
                    } catch (Throwable t) {
                        log("et insert failed: " + t);
                    }
                }
            });

            // 兜底：任何一次取列表都保证有 1/24（存在多个组件实例，只 patch reInit 会漏）
            XposedBridge.hookAllMethods(et, "getItems", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        Object modeObj = XposedHelpers.getObjectField(param.thisObject, "mItems");
                        if (modeObj == null) {
                            return;
                        }
                        List<?> ensured = ensureEt24(param.thisObject, et);
                        if (ensured != null) {
                            param.setResult(ensured);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });

            // 显示：ManuallyET 自己重写了 getValueDisplayString，命中 1/24 时直接给文案资源
            XposedBridge.hookAllMethods(et, "getValueDisplayString", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        Object v = XposedHelpers.callMethod(param.thisObject, "getComponentValue", param.args[0]);
                        if (ET_24_VALUE.equals(v)) {
                            param.setResult(FAKE_RES_ID);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });

            // 显示文案：1/24 没有对应字符串资源，用假 id 接管
            XC_MethodHook resHook = new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    Object id = param.args.length > 0 ? param.args[0] : null;
                    if (id instanceof Integer && (Integer) id == FAKE_RES_ID) {
                        param.setResult("1/24");
                    }
                }
            };
            Class<?> res = XposedHelpers.findClass("android.content.res.Resources", cl);
            XposedBridge.hookAllMethods(res, "getString", resHook);
            XposedBridge.hookAllMethods(res, "getText", resHook);

            log("shutter hook installed");
        } catch (Throwable t) {
            log("shutter hook failed: " + t);
        }
    }

    private static void insertEt24(Object self, Class<?> etCls) {
        ensureEt24(self, etCls);
    }

    /** 保证 mItems 里含 1/24，返回最新列表（已插入时返回 null 表示无需替换） */
    private static List<?> ensureEt24(Object self, Class<?> etCls) {
        List<?> items = (List<?>) XposedHelpers.getObjectField(self, "mItems");
        if (items == null) {
            return null;
        }
        for (Object it : items) {
            if (ET_24_VALUE.equals(XposedHelpers.getObjectField(it, "mValue"))) {
                return null;
            }
        }

        Class<?> itemCls = XposedHelpers.findClass(CLS_ITEM, etCls.getClassLoader());
        Object item = XposedHelpers.newInstance(itemCls,
                new Class<?>[]{int.class, int.class, int.class, String.class},
                -1, -1, FAKE_RES_ID, ET_24_VALUE);

        long target = Long.parseLong(ET_24_VALUE);
        List<Object> rebuilt = new ArrayList<Object>(items.size() + 1);
        boolean inserted = false;
        for (Object it : items) {
            if (!inserted) {
                String v = (String) XposedHelpers.getObjectField(it, "mValue");
                if (isNumeric(v) && Long.parseLong(v) > target) {
                    rebuilt.add(item);
                    inserted = true;
                }
            }
            rebuilt.add(it);
        }
        if (!inserted) {
            rebuilt.add(item);
        }
        List<Object> unmodifiable = Collections.unmodifiableList(rebuilt);
        XposedHelpers.setObjectField(self, "mItems", unmodifiable);

        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < rebuilt.size(); i++) {
            sb.append(XposedHelpers.getObjectField(rebuilt.get(i), "mValue"));
            if (i != rebuilt.size() - 1) sb.append(", ");
        }
        log("shutter items " + sb.append("]"));
        return unmodifiable;
    }

    private static boolean isNumeric(String s) {
        if (s == null || s.length() == 0) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            if (!Character.isDigit(s.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    /**
     * 判断这次 setComponentValue 是不是用户点了帧率那一行。
     * 只靠调用栈不行：关闭面板的那次触摸也会把相机内部的回写带进同一条分发链路。
     * 所以记录最后一次抬手的屏幕坐标，落点在帧率行范围内才算用户操作。
     */
    private static boolean isFromUserInput() {
        if (System.currentTimeMillis() - sTouchAt > 600L) {
            return false;
        }
        if (sTouchY < FPS_ROW_TOP || sTouchY > FPS_ROW_BOTTOM) {
            return false;
        }
        // 一次触摸只认一次：相机紧接着会自己再写一个 30，
        // 若不做消费，那次回写也会落进同一个时间窗被当成用户操作
        sTouchAt = 0L;
        return true;
    }

    private static boolean isKnownFps(String v) {
        return "24".equals(v) || "30".equals(v) || "60".equals(v) || "120".equals(v);
    }

    private static void onVideoInit(Object self, int mode) {
        if (!sEnabled) {
            return;
        }
        if (mode != 162 && mode != 180) {
            return;
        }
        sLastInitAt = System.currentTimeMillis();
        if (QUALITY_8K.equals(sQuality)) {
            return;
        }

        // 1. 解除强制帧率（超级防抖/自动变焦/AI增强/VHDR/美颜/PRO-LOG 会把它设成 {"30"}）
        try {
            Object forced = XposedHelpers.getObjectField(self, "mForceValue");
            if (forced != null) {
                XposedHelpers.setObjectField(self, "mForceValue", null);
                log("cleared forced fps " + describeArray(forced));
            }
        } catch (Throwable t) {
            log("clear mForceValue failed: " + t);
        }

        // 2. 让 24fps 可点并排到最前
        Class<?> cls = self.getClass();
        List<?> items = (List<?>) XposedHelpers.getObjectField(self, "mItems");
        if (items != null && !items.isEmpty()) {
            Object item24 = null;
            for (Object it : items) {
                if ("24".equals(XposedHelpers.getObjectField(it, "mValue"))) {
                    item24 = it;
                    break;
                }
            }
            if (item24 == null) {
                item24 = obtainItem24(cls, items);
            }
            if (item24 != null) {
                XposedHelpers.setBooleanField(item24, "mIsDisabled", Boolean.FALSE);
                if (items.get(0) != item24) {
                    List<Object> rebuilt = new ArrayList<Object>(items.size() + 1);
                    rebuilt.add(item24);
                    for (Object it : items) {
                        if (it != item24) {
                            rebuilt.add(it);
                        }
                    }
                    XposedHelpers.setObjectField(self, "mItems", Collections.unmodifiableList(rebuilt));
                    items = rebuilt;
                }
                log("items " + describe(items));
            }
        }

    }

    private static String describeArray(Object arr) {
        if (arr instanceof Object[]) {
            StringBuilder sb = new StringBuilder("[");
            Object[] a = (Object[]) arr;
            for (int i = 0; i < a.length; i++) {
                sb.append(a[i]);
                if (i != a.length - 1) sb.append(", ");
            }
            return sb.append("]").toString();
        }
        return String.valueOf(arr);
    }

    private static String describe(List<?> items) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < items.size(); i++) {
            Object it = items.get(i);
            sb.append((String) XposedHelpers.getObjectField(it, "mValue"));
            Object dis = XposedHelpers.getObjectField(it, "mIsDisabled");
            sb.append(Boolean.TRUE.equals(dis) ? "(x)" : "(ok)");
            if (i != items.size() - 1) sb.append(", ");
        }
        return sb.append("]").toString();
    }

    private static Object obtainItem24(Class<?> cls, List<?> items) {
        try {
            List<?> all = (List<?>) XposedHelpers.getStaticObjectField(cls, "ALL_FPS_ITEMS");
            if (all != null) {
                for (Object it : all) {
                    if ("24".equals(XposedHelpers.getObjectField(it, "mValue"))) {
                        return it;
                    }
                }
            }
        } catch (Throwable ignored) {
        }

        int icon = RES_ICON_24;
        for (Object it : items) {
            if ("30".equals(XposedHelpers.getObjectField(it, "mValue"))) {
                icon = (Integer) XposedHelpers.getObjectField(it, "mIconRes");
                break;
            }
        }
        try {
            Class<?> itemCls = XposedHelpers.findClass(CLS_ITEM, cls.getClassLoader());
            return XposedHelpers.newInstance(itemCls,
                    new Class<?>[]{int.class, int.class, int.class, String.class},
                    icon, icon, RES_TITLE_24, "24");
        } catch (Throwable t) {
            log("cannot build 24 item: " + t);
            return null;
        }
    }

    private static void log(String msg) {
        XposedBridge.log(TAG + ": " + msg);
    }
}

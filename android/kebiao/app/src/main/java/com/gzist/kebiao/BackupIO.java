package com.gzist.kebiao;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * 课表备份：把「多课表档案 + 各档案缓存 + 学期起始 + 显示设置」打成一个 JSON，
 * 在另一台设备导入后即可直接看课表（不含登录会话，换机后要同步时再扫码）。
 */
final class BackupIO {

    private static final int FORMAT = 1;
    private static final String APP_TAG = "kebiao";

    /** 这些键属于本机内部状态，不写进备份 */
    private static boolean skipKey(String k) {
        if (k.startsWith("cas_")) return true;   // 统一认证会话不外带（也没法跨机解密）
        return k.equals("has_intro") || k.equals("active_user") || k.equals("accounts")
                || k.equals("profiles") || k.equals("active_profile")
                || k.startsWith("acct_") || k.startsWith("tmp_");
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(Str.prefs(), Context.MODE_PRIVATE);
    }

    static String exportJson(Context ctx) throws Exception {
        SharedPreferences p = prefs(ctx);
        JSONObject root = new JSONObject();
        root.put("app", APP_TAG);
        root.put("format", FORMAT);
        root.put("version", "3.1");
        root.put("exportedAt", System.currentTimeMillis());

        // 课表档案（含名称），导入后原样恢复
        JSONArray profiles = new JSONArray(p.getString("profiles", "[]"));
        root.put("profiles", profiles);
        root.put("activeProfile", p.getString("active_profile", ""));

        // 只导出账号的学号：会话加密绑定本机 Keystore，换机解不开，带了也没用
        JSONArray users = new JSONArray();
        JSONArray accounts = new JSONArray(p.getString("accounts", "[]"));
        for (int i = 0; i < accounts.length(); i++) {
            JSONObject a = accounts.optJSONObject(i);
            String u = a == null ? "" : a.optString("u");
            if (!u.isEmpty()) users.put(u);
        }
        root.put("users", users);

        // 其余全部按「键 → 值」导出：cache_* / last_fetch_* / term_* / home_week_* / 设置
        JSONObject data = new JSONObject();
        for (Map.Entry<String, ?> en : p.getAll().entrySet()) {
            String k = en.getKey();
            if (skipKey(k)) continue;
            Object v = en.getValue();
            if (v instanceof String || v instanceof Boolean
                    || v instanceof Integer || v instanceof Long) {
                data.put(k, v);
            }
        }
        root.put("data", data);
        return root.toString(2);
    }

    /** 只校验格式，不写任何数据 */
    static void validate(String json) throws Exception {
        JSONObject root = new JSONObject(json);
        if (!APP_TAG.equals(root.optString("app"))) {
            throw new Exception("不是课表备份文件");
        }
        if (root.optJSONArray("profiles") == null && root.optJSONObject("data") == null) {
            throw new Exception("备份内容为空");
        }
    }

    /** @return {档案数, 账号数, 数据键数} */
    static int[] importJson(Context ctx, String json, boolean merge) throws Exception {
        JSONObject root = new JSONObject(json);
        if (!APP_TAG.equals(root.optString("app"))) {
            throw new Exception("不是课表备份文件");
        }
        SharedPreferences p = prefs(ctx);
        SharedPreferences.Editor e = p.edit();
        if (!merge) e.clear();

        JSONArray profiles = root.optJSONArray("profiles");
        JSONArray users = root.optJSONArray("users");
        JSONObject data = root.optJSONObject("data");

        // 账号：合并时保留本机会话，只为缺失的学号建「空会话」槽位；
        // 替换模式则从空列表开始（本机会话本来就要重登）
        Set<String> known = new HashSet<>();
        JSONArray accArr = merge ? new JSONArray(p.getString("accounts", "[]")) : new JSONArray();
        for (int i = 0; i < accArr.length(); i++) {
            JSONObject a = accArr.optJSONObject(i);
            if (a != null) known.add(a.optString("u"));
        }
        int newAccounts = 0;
        if (users != null) {
            for (int i = 0; i < users.length(); i++) {
                String u = users.optString(i, "");
                if (u.isEmpty() || known.contains(u)) continue;
                JSONObject a = new JSONObject();
                a.put("u", u);
                a.put("p", "");
                a.put("cookies", "");
                accArr.put(a);
                known.add(u);
                newAccounts++;
            }
        }
        e.putString("accounts", accArr.toString());

        int itemCount = 0;
        if (data != null) {
            java.util.Iterator<String> it = data.keys();
            while (it.hasNext()) {
                String k = it.next();
                if (skipKey(k)) continue;
                Object v = data.get(k);
                if (v instanceof String) e.putString(k, (String) v);
                else if (v instanceof Boolean) e.putBoolean(k, (Boolean) v);
                else if (v instanceof Integer) e.putInt(k, (Integer) v);
                else if (v instanceof Long) e.putLong(k, (Long) v);
                else if (v instanceof Double) e.putLong(k, ((Double) v).longValue());
                itemCount++;
            }
        }

        int profileCount = 0;
        if (profiles != null) {
            if (merge) {
                JSONArray cur = new JSONArray(p.getString("profiles", "[]"));
                Set<String> ids = new HashSet<>();
                for (int i = 0; i < cur.length(); i++) {
                    JSONObject o = cur.optJSONObject(i);
                    if (o != null) ids.add(o.optString("id"));
                }
                for (int i = 0; i < profiles.length(); i++) {
                    JSONObject o = profiles.optJSONObject(i);
                    if (o == null) continue;
                    String id = o.optString("id");
                    if (id.isEmpty() || ids.contains(id)) continue;
                    cur.put(o);
                    ids.add(id);
                }
                e.putString("profiles", cur.toString());
                profileCount = cur.length();
            } else {
                e.putString("profiles", profiles.toString());
                profileCount = profiles.length();
            }
            String active = root.optString("activeProfile", "");
            if (!active.isEmpty()) {
                e.putString("active_profile", active);
                JSONObject ap = null;
                for (int i = 0; i < profiles.length(); i++) {
                    JSONObject o = profiles.optJSONObject(i);
                    if (o != null && active.equals(o.optString("id"))) ap = o;
                }
                if (ap != null) e.putString("active_user", ap.optString("u"));
            }
        }
        e.apply();
        return new int[]{profileCount, newAccounts, itemCount};
    }
}

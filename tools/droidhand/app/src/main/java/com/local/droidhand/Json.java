package com.local.droidhand;

import org.json.JSONException;
import org.json.JSONObject;

/** 统一的 JSON 小工具，避免各处重复 try/catch。 */
final class Json {

    private Json() {
    }

    static JSONObject object() {
        return new JSONObject();
    }

    static JSONObject ok() {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", true);
        } catch (JSONException ignored) {
        }
        return o;
    }

    static JSONObject error(String code) {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", false);
            o.put("error", code == null ? "error" : code);
        } catch (JSONException ignored) {
        }
        return o;
    }

    static JSONObject put(JSONObject o, String key, Object value) {
        try {
            o.put(key, value);
        } catch (JSONException ignored) {
        }
        return o;
    }
}

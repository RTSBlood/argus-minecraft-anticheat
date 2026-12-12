package dev.argus.util;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;

import java.util.Collection;
import java.util.Map;

/** Petits utilitaires JSON (Gson est déjà fourni par le serveur). */
public final class J {
    private J() {}

    /** J.o("a", 1, "b", "x") -> {"a":1,"b":"x"} */
    public static JsonObject o(Object... kv) {
        JsonObject j = new JsonObject();
        for (int i = 0; i + 1 < kv.length; i += 2) j.add(String.valueOf(kv[i]), el(kv[i + 1]));
        return j;
    }

    public static JsonElement el(Object v) {
        if (v == null) return JsonNull.INSTANCE;
        if (v instanceof JsonElement e) return e;
        if (v instanceof Number n) return new com.google.gson.JsonPrimitive(n);
        if (v instanceof Boolean b) return new com.google.gson.JsonPrimitive(b);
        if (v instanceof Collection<?> c) return arr(c);
        if (v instanceof Map<?, ?> m) {
            JsonObject j = new JsonObject();
            m.forEach((k, val) -> j.add(String.valueOf(k), el(val)));
            return j;
        }
        if (v instanceof Object[] a) return arr(java.util.Arrays.asList(a));
        return new com.google.gson.JsonPrimitive(v.toString());
    }

    public static JsonArray arr(Collection<?> c) {
        JsonArray a = new JsonArray();
        for (Object x : c) a.add(el(x));
        return a;
    }

    public static String str(JsonObject o, String k, String def) {
        JsonElement e = o == null ? null : o.get(k);
        return e == null || e.isJsonNull() ? def : e.getAsString();
    }

    public static int num(JsonObject o, String k, int def) {
        JsonElement e = o == null ? null : o.get(k);
        try {
            return e == null || e.isJsonNull() ? def : e.getAsInt();
        } catch (RuntimeException ex) {
            return def;
        }
    }

    public static long lng(JsonObject o, String k, long def) {
        JsonElement e = o == null ? null : o.get(k);
        try {
            return e == null || e.isJsonNull() ? def : e.getAsLong();
        } catch (RuntimeException ex) {
            return def;
        }
    }

    public static boolean bool(JsonObject o, String k, boolean def) {
        JsonElement e = o == null ? null : o.get(k);
        try {
            return e == null || e.isJsonNull() ? def : e.getAsBoolean();
        } catch (RuntimeException ex) {
            return def;
        }
    }

    public static double round(double v, int places) {
        double p = Math.pow(10, places);
        return Math.round(v * p) / p;
    }
}

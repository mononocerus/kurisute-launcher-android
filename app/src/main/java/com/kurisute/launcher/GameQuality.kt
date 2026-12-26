package com.kurisute.launcher

import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.os.Build
import android.webkit.WebView

internal object GameQuality {
    // Five-tap contrast adaptive sharpening. Back off near clipping and keep flat colors stable.
    private const val CAS = """
        uniform shader src;
        half4 main(float2 pos) {
            half4 center = src.eval(pos);
            half3 n = src.eval(pos + float2(0.0, -1.0)).rgb;
            half3 s = src.eval(pos + float2(0.0, 1.0)).rgb;
            half3 e = src.eval(pos + float2(1.0, 0.0)).rgb;
            half3 w = src.eval(pos + float2(-1.0, 0.0)).rgb;
            half3 lo = min(center.rgb, min(min(n,s), min(e,w)));
            half3 hi = max(center.rgb, max(max(n,s), max(e,w)));
            half3 weight = -0.14 * sqrt(clamp(min(lo, 1.0-hi) / max(hi, half3(0.001)), 0.0, 1.0));
            half3 rgb = (center.rgb + weight * (n+s+e+w)) / (1.0 + 4.0 * weight);
            half luma = dot(rgb, half3(0.2126, 0.7152, 0.0722));
            return half4(clamp(mix(half3(luma), rgb, 1.07), 0.0, 1.0), center.a);
        }
    """

    fun apply(view: WebView, tier: Int): Boolean {
        if (Build.VERSION.SDK_INT < 33) return false
        return try {
            view.setRenderEffect(if (tier == 0) null else
                RenderEffect.createRuntimeShaderEffect(RuntimeShader(CAS), "src"))
            tier != 0
        } catch (_: IllegalArgumentException) {
            view.setRenderEffect(null)
            false
        }
    }
}

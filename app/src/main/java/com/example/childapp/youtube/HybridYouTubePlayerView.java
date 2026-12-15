package com.example.childapp.youtube;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Color;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

public final class HybridYouTubePlayerView {

    private final WebView webView;
    private String currentVideoId = "";
    private boolean triedMobileWatch = false;

    @SuppressLint("SetJavaScriptEnabled")
    public HybridYouTubePlayerView(Context ctx, ViewGroup container) {
        webView = new WebView(ctx);
        webView.setBackgroundColor(Color.BLACK);
        webView.setLayerType(View.LAYER_TYPE_HARDWARE, null);

        CookieManager cm = CookieManager.getInstance();
        cm.setAcceptCookie(true);
        cm.setAcceptThirdPartyCookies(webView, true);

        WebSettings ws = webView.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setDatabaseEnabled(true);
        ws.setMediaPlaybackRequiresUserGesture(false);
        ws.setLoadWithOverviewMode(true);
        ws.setUseWideViewPort(true);
        ws.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        ws.setUserAgentString(VpnResilientNetwork.USER_AGENT);

        webView.setWebChromeClient(new WebChromeClient());
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return false;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                view.evaluateJavascript(
                    "(function(){" +
                    "  var err = document.querySelector('.ytp-error');" +
                    "  if (err && err.innerText && err.innerText.length > 0) {" +
                    "    window.location.href = 'https://m.youtube.com/watch?v=" + currentVideoId + "';" +
                    "    return;" +
                    "  }" +
                    "  var v = document.querySelector('video');" +
                    "  if (v) { v.muted = false; v.play(); }" +
                    "  var btn = document.querySelector('.ytp-large-play-button, .ytp-play-button');" +
                    "  if (btn) btn.click();" +
                    "})();",
                    null
                );
            }
        });

        container.addView(webView, 0, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
        ));
    }

    public void playVideo(String videoId) {
        this.currentVideoId = videoId;
        this.triedMobileWatch = false;
        webView.setVisibility(View.VISIBLE);
        webView.bringToFront();
        // Direct m.youtube.com watch page with auto-play injection works even for music videos
        webView.loadUrl("https://m.youtube.com/watch?v=" + videoId);
    }

    public void hideAndStop() {
        webView.loadUrl("about:blank");
        webView.setVisibility(View.GONE);
    }
}

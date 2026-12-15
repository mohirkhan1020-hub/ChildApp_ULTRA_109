package com.example.childapp.activities;

import android.annotation.SuppressLint;
import android.graphics.Color;
import android.os.Bundle;
import android.view.Gravity;
import android.webkit.CookieManager;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;

import com.example.childapp.youtube.VpnResilientNetwork;
import com.google.android.material.button.MaterialButton;

public class YouTubeLoginActivity extends AppCompatActivity {

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#0B0F19"));

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(24, 18, 24, 18);
        bar.setBackgroundColor(Color.parseColor("#111827"));

        TextView title = new TextView(this);
        title.setText("Sign in for Restricted & 1080p Videos");
        title.setTextColor(Color.WHITE);
        title.setTextSize(13.5f);
        title.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1f));
        bar.addView(title);

        MaterialButton btnDone = new MaterialButton(this);
        btnDone.setText("Done");
        btnDone.setBackgroundColor(Color.parseColor("#2563EB"));
        btnDone.setTextColor(Color.WHITE);
        btnDone.setOnClickListener(v -> {
            CookieManager.getInstance().flush();
            VpnResilientNetwork.resetClientOnVpnChange();
            Toast.makeText(this, "YouTube Session Saved!", Toast.LENGTH_SHORT).show();
            finish();
        });
        bar.addView(btnDone);
        root.addView(bar);

        WebView wv = new WebView(this);
        CookieManager.getInstance().setAcceptCookie(true);
        CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true);
        WebSettings ws = wv.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setUserAgentString(VpnResilientNetwork.USER_AGENT);
        wv.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                String cookies = CookieManager.getInstance().getCookie("https://www.youtube.com");
                if (cookies != null && (cookies.contains("SAPISID=") || cookies.contains("SID="))) {
                    CookieManager.getInstance().flush();
                    VpnResilientNetwork.resetClientOnVpnChange();
                    Toast.makeText(YouTubeLoginActivity.this, "Google Account Connected! Tap Done.", Toast.LENGTH_SHORT).show();
                }
            }
        });
        wv.loadUrl("https://accounts.google.com/ServiceLogin?service=youtube&continue=https://m.youtube.com");
        root.addView(wv, new LinearLayout.LayoutParams(-1, 0, 1f));

        setContentView(root);
    }
}

package com.meow.projects.runtime;

import android.annotation.SuppressLint;
import android.app.Service;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.RemoteException;
import android.view.View;
import android.webkit.ConsoleMessage;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import java.io.ByteArrayInputStream;
import java.util.Collections;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

/** Runs a candidate in the same sandbox as project previews with a separate WebView profile. */
public final class ProjectPreviewCheck extends Service {
    private static final int START = 1;
    private static final int RESULT = 2;
    private static final String UNAVAILABLE = "The offline preview checker could not start.";
    private static final String TIMEOUT = "The preview did not finish starting.";
    private static final long RENDER_TIMEOUT_MS = 6_000;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable expire = () -> finish(TIMEOUT);
    private Messenger recipient;
    private WebView view;
    private final Messenger incoming = new Messenger(new Handler(Looper.getMainLooper(), message -> {
        if (message.what != START || message.replyTo == null) return false;
        if (recipient != null) send(message.replyTo, UNAVAILABLE);
        else startCheck(message.getData(), message.replyTo);
        return true;
    }));

    /** Called from the project worker, while the candidate is still in memory. */
    public static String check(Context context, String wrapper, String candidate, String media, String token) {
        if (Looper.myLooper() == Looper.getMainLooper()) return UNAVAILABLE;
        CompletableFuture<String> outcome = new CompletableFuture<>();
        Messenger reply = new Messenger(new Handler(Looper.getMainLooper(), message -> {
            if (message.what != RESULT) return false;
            outcome.complete(message.getData().getString("error"));
            return true;
        }));
        Bundle parameters = new Bundle();
        parameters.putString("wrapper", wrapper);
        parameters.putString("candidate", candidate);
        parameters.putString("media", media);
        parameters.putString("token", token);
        ServiceConnection connection = new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName name, IBinder binder) {
                Message request = Message.obtain(null, START);
                request.setData(parameters);
                request.replyTo = reply;
                try {
                    new Messenger(binder).send(request);
                } catch (RemoteException error) {
                    outcome.complete(UNAVAILABLE);
                }
            }

            @Override public void onServiceDisconnected(ComponentName name) {
                outcome.complete(UNAVAILABLE);
            }

            @Override public void onBindingDied(ComponentName name) {
                outcome.complete(UNAVAILABLE);
            }

            @Override public void onNullBinding(ComponentName name) {
                outcome.complete(UNAVAILABLE);
            }
        };
        Intent intent = new Intent(context, ProjectPreviewCheck.class);
        if (!context.bindService(intent, connection, Context.BIND_AUTO_CREATE)) return UNAVAILABLE;
        try {
            return outcome.get(9, TimeUnit.SECONDS);
        } catch (TimeoutException error) {
            return TIMEOUT;
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            return UNAVAILABLE;
        } catch (ExecutionException error) {
            return UNAVAILABLE;
        } finally {
            context.unbindService(connection);
        }
    }

    @Override public IBinder onBind(Intent intent) {
        return incoming.getBinder();
    }

    @SuppressLint("SetJavaScriptEnabled")
    private void startCheck(Bundle parameters, Messenger reply) {
        recipient = reply;
        String wrapper = parameters.getString("wrapper");
        String candidate = parameters.getString("candidate");
        Pattern allowedMedia = Pattern.compile(Pattern.quote(parameters.getString("media"))
            + "[0-9a-f]{16}\\.[a-z0-9]+(?:\\?[^#]*)?");
        String marker = "meow-preview-" + parameters.getString("token") + ":";
        try {
            WebView checkedView = new WebView(this);
            view = checkedView;
            view.getSettings().setJavaScriptEnabled(true);
            view.getSettings().setAllowFileAccess(false);
            view.getSettings().setAllowContentAccess(false);
            view.getSettings().setSafeBrowsingEnabled(false);
            view.setWebViewClient(new WebViewClient() {
                @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                    String target = request.getUrl().toString();
                    if ("GET".equals(request.getMethod()) &&
                        (target.equals(wrapper) || target.equals(candidate) || allowedMedia.matcher(target).matches())) {
                        return null;
                    }
                    return new WebResourceResponse("text/plain", "UTF-8", 403, "Forbidden",
                        Collections.emptyMap(), new ByteArrayInputStream(new byte[0]));
                }

                @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                    return request.isForMainFrame() || !candidate.equals(request.getUrl().toString());
                }

                @Override public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                    if (request.isForMainFrame()) main.post(() -> finishIfCurrent(checkedView, UNAVAILABLE));
                }

                @Override public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                    finishIfCurrent(checkedView, "The preview stopped while starting.");
                    return true;
                }
            });
            view.setWebChromeClient(new WebChromeClient() {
                @Override public boolean onConsoleMessage(ConsoleMessage message) {
                    if (wrapper.equals(message.sourceId()) && message.message().startsWith(marker)) {
                        String result = message.message().substring(marker.length());
                        if (result.equals("ok")) main.post(() -> finishIfCurrent(checkedView, null));
                        else if (result.startsWith("error:")) {
                            main.post(() -> finishIfCurrent(checkedView, result.substring(6)));
                        }
                    }
                    return true;
                }
            });
            float density = getResources().getDisplayMetrics().density;
            int width = Math.round(420 * density);
            int height = Math.round(800 * density);
            view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                         View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
            view.layout(0, 0, width, height);
            main.postDelayed(expire, RENDER_TIMEOUT_MS);
            view.loadUrl(wrapper);
        } catch (RuntimeException error) {
            finish(UNAVAILABLE);
        }
    }

    private void finishIfCurrent(WebView checkedView, String error) {
        if (view == checkedView) finish(error);
    }

    private void finish(String error) {
        main.removeCallbacks(expire);
        if (view != null) {
            view.destroy();
            view = null;
        }
        if (recipient != null) {
            send(recipient, error);
            recipient = null;
        }
    }

    private static void send(Messenger recipient, String error) {
        Message response = Message.obtain(null, RESULT);
        response.getData().putString("error", error);
        try {
            recipient.send(response);
        } catch (RemoteException ignored) {
            // The originating project worker has already stopped.
        }
    }

    @Override public void onDestroy() {
        finish(UNAVAILABLE);
        super.onDestroy();
    }
}

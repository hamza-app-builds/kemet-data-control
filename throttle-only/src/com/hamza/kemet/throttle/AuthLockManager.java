package com.hamza.kemet.throttle;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.hardware.biometrics.BiometricManager;
import android.hardware.biometrics.BiometricPrompt;
import android.os.Build;
import android.os.CancellationSignal;
import android.text.InputType;
import android.view.Gravity;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

/**
 * Biometric (Fingerprint / Face Unlock via platform BiometricPrompt) + PIN Fallback Lock Manager.
 * Zero AndroidX dependencies; works cleanly on Android 7-15.
 */
public final class AuthLockManager {
    public interface Callback {
        void onUnlocked();
        void onCancelled();
    }

    private AuthLockManager() {}

    public static boolean isBiometricAvailable(Activity act) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return false;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                BiometricManager bm = act.getSystemService(BiometricManager.class);
                if (bm == null) return false;
                int res = bm.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG
                        | BiometricManager.Authenticators.BIOMETRIC_WEAK);
                return res == BiometricManager.BIOMETRIC_SUCCESS;
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                BiometricManager bm = act.getSystemService(BiometricManager.class);
                return bm != null && bm.canAuthenticate() == BiometricManager.BIOMETRIC_SUCCESS;
            }
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    public static void authenticate(Activity act, RuleStore store, Callback cb) {
        if (!store.hasPinLock()) {
            if (cb != null) cb.onUnlocked();
            return;
        }
        if (store.biometricEnabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && isBiometricAvailable(act)) {
            showBiometricPrompt(act, store, cb);
        } else {
            showPinDialog(act, store, cb);
        }
    }

    private static void showBiometricPrompt(Activity act, RuleStore store, Callback cb) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            showPinDialog(act, store, cb);
            return;
        }
        try {
            BiometricPrompt.Builder b = new BiometricPrompt.Builder(act)
                    .setTitle("🔐 فتح محبس الداتا")
                    .setSubtitle("استخدم بصمة الإصبع أو الوجه، أو اضغط لاستخدام كود PIN")
                    .setNegativeButton("استخدام كود PIN", act.getMainExecutor(), (d, which) ->
                            showPinDialog(act, store, cb));

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                b.setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG
                        | BiometricManager.Authenticators.BIOMETRIC_WEAK);
            }

            CancellationSignal cs = new CancellationSignal();
            b.build().authenticate(cs, act.getMainExecutor(), new BiometricPrompt.AuthenticationCallback() {
                @Override
                public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult result) {
                    if (cb != null) cb.onUnlocked();
                }

                @Override
                public void onAuthenticationError(int errorCode, CharSequence errString) {
                    showPinDialog(act, store, cb);
                }

                @Override
                public void onAuthenticationFailed() {
                    // Let system prompt allow retry or user can tap "استخدام كود PIN"
                }
            });
        } catch (Exception t) {
            showPinDialog(act, store, cb);
        }
    }

    public static void showPinDialog(Activity act, RuleStore store, Callback cb) {
        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = ThemePalette.dp(act, 20);
        box.setPadding(pad, ThemePalette.dp(act, 14), pad, ThemePalette.dp(act, 6));

        TextView hint = new TextView(act);
        hint.setText("أدخل الرقم السري (PIN) لفتح محبس الداتا:");
        hint.setTextSize(14f);
        box.addView(hint);

        EditText inp = new EditText(act);
        inp.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        inp.setHint("••••");
        inp.setGravity(Gravity.CENTER);
        inp.setTextSize(20f);
        box.addView(inp);

        AlertDialog.Builder ab = new AlertDialog.Builder(act)
                .setTitle("🔐 قفل محبس الداتا")
                .setView(box)
                .setCancelable(false)
                .setPositiveButton("فتح", null)
                .setNegativeButton("خروج", (d, w) -> {
                    if (cb != null) cb.onCancelled();
                });

        if (store.biometricEnabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && isBiometricAvailable(act)) {
            ab.setNeutralButton("👆 بصمة/وجه", (d, w) -> showBiometricPrompt(act, store, cb));
        }

        AlertDialog dlg = ab.create();
        dlg.setOnShowListener(dialog -> dlg.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener(v -> {
            String pin = inp.getText() != null ? inp.getText().toString().trim() : "";
            long lockRemaining = store.getPinLockRemainingMs();
            if (lockRemaining > 0L) {
                long seconds = (lockRemaining + 999L) / 1000L;
                Toast.makeText(act, "⏳ تم إيقاف المحاولات مؤقتًا. حاول بعد " + seconds + " ثانية.", Toast.LENGTH_LONG).show();
                return;
            }
            if (store.verifyPin(pin)) {
                dlg.dismiss();
                if (cb != null) cb.onUnlocked();
            } else {
                long remaining = store.getPinLockRemainingMs();
                String message = remaining > 0L
                        ? "⏳ محاولات كثيرة. انتظر " + ((remaining + 999L) / 1000L) + " ثانية."
                        : "❌ الرقم السري غير صحيح";
                Toast.makeText(act, message, Toast.LENGTH_LONG).show();
                inp.setText("");
            }
        }));
        dlg.show();
    }
}

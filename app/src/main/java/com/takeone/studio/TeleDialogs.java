package com.takeone.studio;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.DisplayMetrics;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.TextView;

/**
 * Teleprompter dialogs: the script editor (with .txt/.docx import).
 *
 * <p>Tuning (speed, words-per-line, size, mirror) lives in the studio's
 * inline {@code TeleValue} controls now; the old tuner sheet is gone.
 */
public final class TeleDialogs {

    /** Unsaved editor text, retained across rotation and tap-outside. */
    private static String pendingScript;

    private TeleDialogs() {}

    /**
     * Views of the currently open editor, so a file picked while the dialog
     * is up can drop the text straight in. Weak references: a static strong
     * reference would leak the whole destroyed Activity if it rotates while
     * the dialog is open. Cleared when the editor closes.
     */
    private static java.lang.ref.WeakReference<android.widget.EditText> openInput;
    private static java.lang.ref.WeakReference<TextView> openMeta;
    private static java.lang.ref.WeakReference<Dialog> openDialog;
    private static java.lang.ref.WeakReference<Dialog> openDiscardConfirm;

    public static String getPendingScript() {
        return pendingScript;
    }

    public static boolean isDiscardConfirmOpen() {
        Dialog c = openDiscardConfirm != null ? openDiscardConfirm.get() : null;
        return c != null && c.isShowing();
    }

    public static void dismissOpenDialogs() {
        Dialog c = openDiscardConfirm != null ? openDiscardConfirm.get() : null;
        openDiscardConfirm = null;
        if (c != null) {
            try { if (c.isShowing()) c.dismiss(); } catch (Exception ignored) {}
        }
        Dialog d = openDialog != null ? openDialog.get() : null;
        openDialog = null;
        if (d != null) {
            try { if (d.isShowing()) d.dismiss(); } catch (Exception ignored) {}
        }
    }

    /** Replaces the open editor's contents with imported text.
     * @return true when an editor was open and received the text */
    public static boolean applyImported(Context ctx, String text, String name,
                                     int wpm) {
        android.widget.EditText input =
                openInput != null ? openInput.get() : null;
        TextView meta = openMeta != null ? openMeta.get() : null;
        if (input == null || text == null) return false;
        input.setText(text);
        input.setSelection(input.getText().length());
        if (meta != null) {
            meta.setText(ctx.getString(R.string.tele_imported, name,
                    TeleMath.wordCount(text)));
        }
        return true;
    }

    public interface ScriptCallback {
        void onScript(String script);
    }

    public interface ImportRequest {
        void onRequestImport();
    }

    /**
     * Applies wide modal sizing, smooth scale+fade animations, and Studio-pane
     * centering (in two-pane mode) so the script editor feels spacious and
     * never overflows the screen or hides its Save/Import action row.
     */
    private static void style(Dialog d, Context hostCtx) {
        Window w = d.getWindow();
        if (w == null) return;
        w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        w.setWindowAnimations(R.style.ModalAnim);
        w.setDimAmount(0.68f);
        w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN
                | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        Activity activity = PaneModalHelper.resolveActivity(hostCtx);
        PaneModalHelper.centerOverPane(d, activity, R.id.studioContainer, true);
    }

    // ---- editor ----

    /** @return the shown dialog, so callers/tests can drive its controls. */
    public static Dialog showEditor(Context ctx, String script, int wpm,
                                    ScriptCallback onSave,
                                    ImportRequest onImport) {
        return showEditor(ctx, script, wpm, onSave, onImport, null, null);
    }

    /** @return the shown dialog, so callers/tests can drive its controls. */
    public static Dialog showEditor(Context ctx, String script, int wpm,
                                    ScriptCallback onSave,
                                    ImportRequest onImport,
                                    Runnable onDismiss) {
        return showEditor(ctx, script, wpm, onSave, onImport, onDismiss, null);
    }

    /** @return the shown dialog, so callers/tests can drive its controls. */
    public static Dialog showEditor(Context ctx, String script, int wpm,
                                    ScriptCallback onSave,
                                    ImportRequest onImport,
                                    Runnable onDismiss,
                                    String initialDraft) {
        return showEditor(ctx, script, wpm, onSave, onImport, onDismiss, initialDraft, null);
    }

    /** @return the shown dialog, so callers/tests can drive its controls. */
    @android.annotation.SuppressLint("ClickableViewAccessibility")
    public static Dialog showEditor(Context ctx, String script, int wpm,
                                    ScriptCallback onSave,
                                    ImportRequest onImport,
                                    Runnable onDismiss,
                                    String initialDraft,
                                    Runnable onReopen) {
        // Single-instance: a second editor would fight the static refs used
        // for import routing and confuse which copy is authoritative.
        EditText already = openInput != null ? openInput.get() : null;
        if (already != null && already.isAttachedToWindow()) {
            android.widget.Toast.makeText(ctx,
                    R.string.tele_editor_open,
                    android.widget.Toast.LENGTH_SHORT).show();
            return null;
        }
        Dialog d = new Dialog(ctx, R.style.TakeOneCenterDialog);
        // Must precede setContentView, or the framework throws
        // "requestFeature() must be called before adding content".
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        d.setCanceledOnTouchOutside(false);
        View root = LayoutInflater.from(ctx)
                .inflate(R.layout.dialog_tele_editor, null);
        d.setContentView(root);

        EditText input = root.findViewById(R.id.teleEditorInput);
        TextView meta = root.findViewById(R.id.teleEditorMeta);
        TextView importBtn = root.findViewById(R.id.teleImportBtn);
        TextView saveBtn = root.findViewById(R.id.teleSaveBtn);

        // Bound the script EditText height to the available screen height so
        // landscape mode and IME never push Save/Import off-screen.
        DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
        boolean isLand = dm.widthPixels > dm.heightPixels;
        ViewGroup.LayoutParams ilp = input.getLayoutParams();
        if (ilp != null) {
            int targetH = isLand
                    ? Math.max(dp(ctx, 64), Math.min(dp(ctx, 120), (int) (dm.heightPixels * 0.30f)))
                    : Math.max(dp(ctx, 140), Math.min(dp(ctx, 260), (int) (dm.heightPixels * 0.36f)));
            ilp.height = targetH;
            input.setMinHeight(isLand ? dp(ctx, 48) : dp(ctx, 72));
            input.setLayoutParams(ilp);
        }
        input.setMaxHeight(isLand ? dp(ctx, 120) : dp(ctx, 260));

        String startingText = initialDraft != null ? initialDraft
                : pendingScript != null ? pendingScript
                : script == null ? "" : script;
        input.setText(startingText);
        if (initialDraft != null) {
            pendingScript = initialDraft;
        }
        input.setSelection(input.getText().length());
        input.setOnTouchListener((v, event) -> {
            if (v.getParent() != null) {
                int action = event.getActionMasked();
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    v.getParent().requestDisallowInterceptTouchEvent(false);
                } else if (v.canScrollVertically(-1) || v.canScrollVertically(1)) {
                    v.getParent().requestDisallowInterceptTouchEvent(true);
                }
            }
            return false;
        });

        Runnable updateMeta = () -> {
            String s = input.getText().toString();
            int words = TeleMath.wordCount(s);
            int secs = TeleMath.estimatedSeconds(words, wpm);
            meta.setText(ctx.getString(R.string.tele_words_format, words,
                    ctx.getString(R.string.tele_seconds_short, secs)));
        };
        updateMeta.run();
        input.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable s) {
                pendingScript = s.toString();
                updateMeta.run();
            }
        });

        OptionsSheet.applyButtonRole(importBtn);
        PressAnim.apply(importBtn);
        importBtn.setOnClickListener(v -> {
            if (onImport != null) onImport.onRequestImport();
        });

        // Explicit Save is the only commit path: Back, tap-outside and
        // rotation dismissals must never overwrite the saved script.
        OptionsSheet.applyButtonRole(saveBtn);
        PressAnim.apply(saveBtn);
        saveBtn.setOnClickListener(v -> {
            String text = input.getText().toString().trim();
            // An empty script is a legitimate state: it clears the prompter
            // instead of being permanently un-saveable.
            pendingScript = null;
            if (onSave != null) onSave.onScript(text);
            d.dismiss();
        });

        openInput = new java.lang.ref.WeakReference<>(input);
        openMeta = new java.lang.ref.WeakReference<>(meta);
        openDialog = new java.lang.ref.WeakReference<>(d);
        style(d, ctx);
        d.show();
        // Only an explicit Save commits. Back, tap-outside and rotation
        // dismissals must never overwrite the saved script.
        d.setOnDismissListener(dd -> {
            if (openDialog != null && openDialog.get() == d) {
                openDialog = null;
            }
            openInput = null;
            openMeta = null;
            if (onDismiss != null) onDismiss.run();
        });
        d.setOnCancelListener(dd -> {
            String current = input.getText().toString();
            String saved = script == null ? "" : script;
            if (current.equals(saved)) {
                pendingScript = null;
                return;
            }
            Activity hostActivity = PaneModalHelper.resolveActivity(ctx);
            if (hostActivity != null) {
                OptionsSheet.setAnchorView(hostActivity.findViewById(R.id.studioContainer));
            }
            final boolean[] reopenOnDismiss = {false};
            Dialog confirm = OptionsSheet.showConfirm(ctx,
                    ctx.getString(R.string.tele_discard_changes_title),
                    ctx.getString(R.string.tele_discard_changes_msg),
                    ctx.getString(R.string.action_discard),
                    true, () -> pendingScript = null);
            if (confirm != null) {
                openDiscardConfirm = new java.lang.ref.WeakReference<>(confirm);
                if (hostActivity != null) {
                    PaneModalHelper.centerOverPane(confirm, hostActivity, R.id.studioContainer, false);
                }
                View cancelBtn = confirm.findViewById(R.id.dialogCancel);
                if (cancelBtn != null) {
                    cancelBtn.setOnClickListener(cv -> {
                        reopenOnDismiss[0] = true;
                        confirm.dismiss();
                    });
                }
                confirm.setOnCancelListener(cd -> reopenOnDismiss[0] = true);
                confirm.setOnDismissListener(cd -> {
                    if (openDiscardConfirm != null && openDiscardConfirm.get() == confirm) {
                        openDiscardConfirm = null;
                    }
                    if (!reopenOnDismiss[0]) return;
                    Activity act = PaneModalHelper.resolveActivity(ctx);
                    if (act == null || act.isFinishing() || act.isDestroyed()
                            || act.isChangingConfigurations()) {
                        return;
                    }
                    if (pendingScript == null) return;
                    if (onReopen != null) {
                        onReopen.run();
                    } else {
                        showEditor(ctx, script, wpm, onSave, onImport, onDismiss, pendingScript, null);
                    }
                });
            }
        });
        return d;
    }

    private static int dp(Context ctx, int dp) {
        return Math.round(dp * ctx.getResources().getDisplayMetrics().density);
    }
}

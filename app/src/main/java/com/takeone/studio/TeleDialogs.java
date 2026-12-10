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
        // landscape mode never pushes Save/Import off-screen.
        DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
        boolean isLand = dm.widthPixels > dm.heightPixels;
        ViewGroup.LayoutParams ilp = input.getLayoutParams();
        if (ilp != null) {
            int targetH = isLand
                    ? Math.max(dp(ctx, 88), Math.min(dp(ctx, 130), (int) (dm.heightPixels * 0.34f)))
                    : Math.max(dp(ctx, 160), Math.min(dp(ctx, 260), (int) (dm.heightPixels * 0.36f)));
            ilp.height = targetH;
            input.setLayoutParams(ilp);
        }
        input.setMaxHeight(isLand ? dp(ctx, 130) : dp(ctx, 260));

        input.setText(pendingScript != null ? pendingScript
                : script == null ? "" : script);
        input.setSelection(input.getText().length());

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
        style(d, ctx);
        d.show();
        // Only an explicit Save commits. Back, tap-outside and rotation
        // dismissals must never overwrite the saved script.
        d.setOnDismissListener(dd -> {
            openInput = null;
            openMeta = null;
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
            OptionsSheet.showConfirm(ctx,
                    ctx.getString(R.string.tele_discard_changes_title),
                    ctx.getString(R.string.tele_discard_changes_msg),
                    ctx.getString(R.string.action_discard),
                    true, () -> pendingScript = null);
        });
        return d;
    }

    private static int dp(Context ctx, int dp) {
        return Math.round(dp * ctx.getResources().getDisplayMetrics().density);
    }
}

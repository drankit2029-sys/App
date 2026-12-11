package com.takeone.studio;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.TransitionDrawable;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.PathInterpolator;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.core.view.AccessibilityDelegateCompat;
import androidx.core.view.ViewCompat;
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat;
import androidx.recyclerview.widget.DiffUtil;
import androidx.recyclerview.widget.RecyclerView;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

public class TakesAdapter extends RecyclerView.Adapter<TakesAdapter.Vh> {

    public interface Listener {
        void onCardClick(Take take);
        void onCardLongPress(Take take);
        void onPlay(Take take);
        void onFavorite(Take take);
        void onRename(Take take);
        void onExport(Take take);
        void onEdit(Take take);
        void onDelete(Take take);
        void onCancelConversion(Take take);
        void onSeek(Take take, long posMs);
    }

    private static final Object PAYLOAD_PLAY_STATE = new Object();
    private static final Object PAYLOAD_META = new Object();
    private static final Object PAYLOAD_SELECTION = new Object();

    private final Listener listener;
    private List<Take> takes = new ArrayList<>();
    private long expandedId = -1;
    private long playingId = -1;
    private boolean paused = false;
    private boolean selectionMode = false;
    private Set<Long> selected = new HashSet<>();
    private final Map<Long, Long> progressMap = new HashMap<>();
    private boolean animateSelectionBind = false;
    private boolean selectionModeJustEntered = false;
    private boolean selectionModeJustExited = false;
    private boolean animateNextEntrance = false;
    private int paneWidthDp = 0;

    /** Selected cards shrink subtly so multi-select reads at a glance without cramping narrow sidebars. */
    private static final float SEL_SCALE = 0.96f;
    /** SeekBar resolution — high enough that progress looks continuous. */
    private static final int SCRUB_MAX = 10000;
    /** Smooth panel expand/collapse duration and deceleration curve. */
    private static final long EXPAND_MS = 220L;
    /** Staggered entrance animation constants (initial load & filter/sort switch). */
    private static final long ENTRANCE_MS = 180L;
    private static final long ENTRANCE_STAGGER_MS = 24L;
    private static final int ENTRANCE_MAX_CARDS = 8;
    private static final float ENTRANCE_RISE_DP = 8f;
    /** Favorite heart tactile micro-scale pulse (1.0 -> 1.24 -> 1.0, 220ms). */
    private static final float FAV_PULSE_PEAK = 1.24f;
    private static final long FAV_PULSE_UP_MS = 88L;
    private static final long FAV_PULSE_DOWN_MS = 132L;
    private static final PathInterpolator EXPAND_INTERPOLATOR =
            new PathInterpolator(0.22f, 1f, 0.36f, 1f);

    /**
     * Arms a one-shot staggered entrance (180ms alpha + 8dp rise) for the next
     * dataset bind (initial load, filter switch, or sort change). Resets right
     * after the visible cards bind so normal scrolling never re-triggers it.
     */
    public void triggerListEntrance() {
        animateNextEntrance = true;
    }

    /**
     * Informs the adapter of the actual Library pane width in dp so cards adapt
     * cleanly to 300-360dp desktop sidebars as well as compact phones.
     */
    public void setPaneWidthDp(int widthDp) {
        if (widthDp <= 0) return;
        boolean hadWidth = this.paneWidthDp > 0;
        boolean oldCompact = this.paneWidthDp < 380;
        boolean newCompact = widthDp < 380;
        this.paneWidthDp = widthDp;
        if (hadWidth && oldCompact != newCompact
                && takes != null && !takes.isEmpty()) {
            notifyDataSetChanged();
        }
    }

    public TakesAdapter(Listener listener) {
        this.listener = listener;
        setHasStableIds(true);
        setStateRestorationPolicy(StateRestorationPolicy.PREVENT_WHEN_EMPTY);
    }

    @Override
    public long getItemId(int position) {
        // Stable ids make RecyclerView query this against its own (possibly
        // stale) position bookkeeping while a rebind is in flight. A
        // converting card that disappears on completion shortens the list, and
        // the out-of-range read used to crash the app right as the user was
        // looking at the finished take.
        if (position < 0 || position >= takes.size()) {
            return RecyclerView.NO_ID;
        }
        return takes.get(position).id;
    }

    public void setTakes(List<Take> takes) {
        setTakesAndState(takes, playingId, paused, selected, selectionMode);
    }

    /**
     * Applies list and playback/selection state in a single pass, so a refresh
     * never issues {@code notifyDataSetChanged()} followed by
     * {@code notifyItemChanged()} in the same UI turn. Under
     * {@code setHasStableIds(true)} with an id that just changed sign (a
     * converting card becoming its finished Room take) that pairing is what
     * drove RecyclerView into an inconsistent-adapter-state crash.
     */
    public void setTakesAndState(List<Take> takes, long playingId,
                                 boolean paused, Set<Long> selected,
                                 boolean selectionMode) {
        final List<Take> oldList = this.takes != null
                ? new ArrayList<>(this.takes) : Collections.emptyList();
        final List<Take> newList = takes != null
                ? new ArrayList<>(takes) : new ArrayList<>();
        final long oldPlayingId = this.playingId;
        final boolean oldPaused = this.paused;
        final long oldExpandedId = this.expandedId;
        final boolean oldSelectionMode = this.selectionMode;
        final Set<Long> oldSelected = this.selected != null
                ? new HashSet<>(this.selected) : Collections.emptySet();

        // An expanded converting card (negative id) is replaced by a real
        // take when its job finishes. Hand the open state over so the card the
        // user opened stays open instead of silently snapping shut.
        if (expandedId < 0) {
            String rawPath = ConversionJobs.rawForTakeId(expandedId);
            Long completed = rawPath != null
                    ? ConversionJobs.completedTakeIdForRaw(rawPath) : null;
            if (completed != null) expandedId = completed;
        }
        this.playingId = playingId;
        this.paused = paused;
        this.selected = selected != null ? new HashSet<>(selected) : new HashSet<>();
        this.selectionMode = selectionMode;
        this.animateSelectionBind = false;
        this.selectionModeJustEntered = false;
        this.selectionModeJustExited = false;
        if (newList.isEmpty()) {
            this.animateNextEntrance = false;
        }
        // Drop stale expanded refs that are no longer visible.
        boolean expAlive = false;
        for (Take t : newList) {
            if (t.id == expandedId) expAlive = true;
        }
        if (!expAlive) expandedId = -1;

        // Preserve full-rebind path on initial/filter staggered entrance,
        // empty transitions, or negative->positive converting-ID handoffs
        // (stable-ID sign flip).
        boolean conversionHandoff = hasConvertingSignFlip(oldList, newList);
        if (this.animateNextEntrance || conversionHandoff
                || oldList.isEmpty() || newList.isEmpty()) {
            this.takes = newList;
            notifyDataSetChanged();
            return;
        }

        final long newExpandedId = this.expandedId;
        final Set<Long> newSelected = this.selected;
        DiffUtil.DiffResult diff = DiffUtil.calculateDiff(new DiffUtil.Callback() {
            @Override
            public int getOldListSize() {
                return oldList.size();
            }

            @Override
            public int getNewListSize() {
                return newList.size();
            }

            @Override
            public boolean areItemsTheSame(int oldPos, int newPos) {
                return oldList.get(oldPos).id == newList.get(newPos).id;
            }

            @Override
            public boolean areContentsTheSame(int oldPos, int newPos) {
                Take o = oldList.get(oldPos);
                Take n = newList.get(newPos);
                boolean oldPlay = o.id == oldPlayingId;
                boolean newPlay = n.id == playingId;
                boolean oldExp = o.id == oldExpandedId;
                boolean newExp = n.id == newExpandedId;
                boolean oldSel = oldSelectionMode && oldSelected.contains(o.id);
                boolean newSel = selectionMode && newSelected.contains(n.id);
                if (oldPlay != newPlay || (oldPlay && oldPaused != paused)
                        || oldExp != newExp || oldSel != newSel
                        || oldSelectionMode != selectionMode) {
                    return false;
                }
                return Objects.equals(o.title, n.title)
                        && o.durationMs == n.durationMs
                        && Objects.equals(o.dateLabel, n.dateLabel)
                        && Objects.equals(o.format, n.format)
                        && o.favorite == n.favorite
                        && o.converting == n.converting
                        && o.convProgress == n.convProgress
                        && Objects.equals(o.convFormat, n.convFormat)
                        && o.hasFile() == n.hasFile();
            }

            @Nullable
            @Override
            public Object getChangePayload(int oldPos, int newPos) {
                Take o = oldList.get(oldPos);
                Take n = newList.get(newPos);
                boolean oldExp = o.id == oldExpandedId;
                boolean newExp = n.id == newExpandedId;
                boolean oldSel = oldSelectionMode && oldSelected.contains(o.id);
                boolean newSel = selectionMode && newSelected.contains(n.id);
                if (oldExp != newExp || o.converting != n.converting) {
                    return null;
                }
                boolean oldPlay = o.id == oldPlayingId;
                boolean newPlay = n.id == playingId;
                boolean metaSame = Objects.equals(o.title, n.title)
                        && o.durationMs == n.durationMs
                        && Objects.equals(o.dateLabel, n.dateLabel)
                        && Objects.equals(o.format, n.format)
                        && o.favorite == n.favorite
                        && o.convProgress == n.convProgress
                        && Objects.equals(o.convFormat, n.convFormat)
                        && o.hasFile() == n.hasFile();
                if (metaSame && oldSel == newSel && oldSelectionMode == selectionMode
                        && (oldPlay != newPlay || (oldPlay && oldPaused != paused))) {
                    return PAYLOAD_PLAY_STATE;
                }
                if (oldPlay == newPlay && (!oldPlay || oldPaused == paused)
                        && oldSel == newSel && oldSelectionMode == selectionMode) {
                    return PAYLOAD_META;
                }
                if (metaSame && oldPlay == newPlay && (!oldPlay || oldPaused == paused)) {
                    return PAYLOAD_SELECTION;
                }
                return null;
            }
        }, true);
        this.takes = newList;
        diff.dispatchUpdatesTo(this);
    }

    private static boolean hasConvertingSignFlip(List<Take> oldList, List<Take> newList) {
        Set<Long> newIds = new HashSet<>();
        for (Take t : newList) {
            if (t.id < 0) newIds.add(t.id);
        }
        for (Take t : oldList) {
            if (t.id < 0 && !newIds.contains(t.id)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Keeps a recycled or failing holder from animating a view that is no
     * longer attached: a running height animator calling requestLayout() on a
     * detached holder corrupts RecyclerView's layout pass.
     */
    @Override
    public void onViewRecycled(@NonNull Vh h) {
        cancelHolderAnimations(h);
        super.onViewRecycled(h);
    }

    @Override
    public boolean onFailedToRecycleView(@NonNull Vh h) {
        cancelHolderAnimations(h);
        return super.onFailedToRecycleView(h);
    }

    private void cancelHolderAnimations(Vh h) {
        if (h == null) return;
        Object pending = h.expanded.getTag();
        if (pending instanceof ValueAnimator) {
            ((ValueAnimator) pending).cancel();
        }
        h.expanded.setTag(null);
        h.expanded.getLayoutParams().height = ViewGroup.LayoutParams.WRAP_CONTENT;
        h.expanded.setAlpha(1f);
        if (h.expandedContent != null) {
            h.expandedContent.getLayoutParams().height = ViewGroup.LayoutParams.WRAP_CONTENT;
            h.expandedContent.setAlpha(1f);
            h.expandedContent.setTranslationY(0f);
        }
        h.itemView.animate().cancel();
        h.itemView.setAlpha(1f);
        h.itemView.setTranslationY(0f);
        h.cardRoot.animate().cancel();
        h.cardRoot.setScaleX(1f);
        h.cardRoot.setScaleY(1f);
        h.selectBadge.animate().cancel();
        h.selectBadge.setScaleX(1f);
        h.selectBadge.setScaleY(1f);
        h.selectBadge.setAlpha(1f);
        h.boundSelected = false;
        h.boundSelectionMode = false;
        h.boundPlaying = false;
        h.boundPaused = false;
        h.playBtn.animate().cancel();
        h.playBtn.setScaleX(1f);
        h.playBtn.setScaleY(1f);
        h.play.animate().cancel();
        h.play.setAlpha(1f);
        h.play.setScaleX(1f);
        h.play.setScaleY(1f);
        h.play.setRotation(0f);
        h.fav.animate().cancel();
        h.fav.setScaleX(1f);
        h.fav.setScaleY(1f);
        h.chevron.animate().cancel();
        h.chevron.setRotation(0f);
        h.chevron.setScaleX(1f);
        h.chevron.setScaleY(1f);
    }

    public void setExpandedId(long id) {
        long old = expandedId;
        expandedId = id;
        notifyForId(old);
        notifyForId(id);
    }

    public long getExpandedId() {
        return expandedId;
    }

    public void collapseAll() {
        long old = expandedId;
        expandedId = -1;
        notifyForId(old);
    }

    public void setPlayingId(long id) {
        long old = playingId;
        playingId = id;
        notifyForId(old, PAYLOAD_PLAY_STATE);
        notifyForId(id, PAYLOAD_PLAY_STATE);
    }

    public void setPaused(boolean p) {
        paused = p;
        notifyForId(playingId, PAYLOAD_PLAY_STATE);
    }

    /** Single-notify reset of the playing state (avoids double-rebind flicker). */
    public void clearPlaying() {
        long old = playingId;
        playingId = -1;
        paused = false;
        notifyForId(old, PAYLOAD_PLAY_STATE);
    }

    /**
     * Smoothly expands {@code id} (and smoothly collapses any previously
     * expanded card) using the same height/alpha transition as tapping the
     * card body, without triggering a full ViewHolder rebind.
     */
    public void expandDirectIfNeeded(RecyclerView rv, long id) {
        if (rv == null) {
            setExpandedId(id);
            return;
        }
        RecyclerView.ViewHolder curVh = rv.findViewHolderForItemId(id);
        if (expandedId == id) {
            if (curVh instanceof Vh) {
                Vh h = (Vh) curVh;
                if (h.expanded.getVisibility() == View.VISIBLE
                        && !(h.expanded.getTag() instanceof ValueAnimator)) {
                    return;
                }
                animateExpand(h.expanded, h.chevron);
            }
            return;
        }
        toggleExpandedDirect(rv, id);
    }

    /**
     * Updates the playing/paused state and repaints the play/pause button icon
     * directly on visible ViewHolder(s) without notifyItemChanged(), so an
     * in-flight smooth expand animation is never interrupted or snapped.
     */
    public void paintPlayState(RecyclerView rv, long newPlayingId,
                               boolean isPaused) {
        long oldPlayingId = this.playingId;
        this.playingId = newPlayingId;
        this.paused = isPaused;
        if (rv == null) {
            notifyForId(oldPlayingId, PAYLOAD_PLAY_STATE);
            notifyForId(newPlayingId, PAYLOAD_PLAY_STATE);
            return;
        }
        if (oldPlayingId != -1 && oldPlayingId != newPlayingId) {
            RecyclerView.ViewHolder oldVh =
                    rv.findViewHolderForItemId(oldPlayingId);
            if (oldVh instanceof Vh) {
                Vh oh = (Vh) oldVh;
                animatePlayIcon(oh, R.drawable.ic_play, R.string.cd_play);
                applyCardVisualState(oh, false, false, oh.boundSelected, true);
            } else {
                notifyForId(oldPlayingId, PAYLOAD_PLAY_STATE);
            }
        }
        if (newPlayingId != -1) {
            RecyclerView.ViewHolder newVh =
                    rv.findViewHolderForItemId(newPlayingId);
            if (newVh instanceof Vh) {
                Vh nh = (Vh) newVh;
                int iconRes = isPaused ? R.drawable.ic_play : R.drawable.ic_pause;
                int cdRes = isPaused ? R.string.cd_play : R.string.cd_pause;
                animatePlayIcon(nh, iconRes, cdRes);
                applyCardVisualState(nh, true, isPaused, nh.boundSelected, true);
            } else {
                notifyForId(newPlayingId, PAYLOAD_PLAY_STATE);
            }
        }
    }

    private void animatePlayIcon(Vh h, int targetRes, int cdRes) {
        String cd = h.itemView.getContext().getString(cdRes);
        h.playBtn.setContentDescription(cd);
        h.play.setContentDescription(cd);
        if (h.boundPlayRes == targetRes) return;
        h.boundPlayRes = targetRes;
        h.play.animate().cancel();
        h.play.animate()
                .alpha(0f)
                .scaleX(0.84f)
                .scaleY(0.84f)
                .rotation(12f)
                .setDuration(80L)
                .setInterpolator(PressAnim.FAST_OUT_SLOW_IN)
                .withEndAction(() -> {
                    h.play.setImageResource(targetRes);
                    h.play.setRotation(-12f);
                    h.play.animate()
                            .alpha(1f)
                            .scaleX(1f)
                            .scaleY(1f)
                            .rotation(0f)
                            .setDuration(140L)
                            .setInterpolator(EXPAND_INTERPOLATOR)
                            .start();
                })
                .start();
    }

    public void refreshItem(long id) {
        notifyForId(id);
    }

    /**
     * Update only the heart artwork with a tactile micro-scale pulse
     * (1.0 -> 1.24 -> 1.0, 220ms total) and smooth alpha transition, no rebind.
     */
    public void paintFavorite(RecyclerView rv, long id, boolean fav) {
        if (rv == null) return;
        RecyclerView.ViewHolder vh = rv.findViewHolderForItemId(id);
        if (vh instanceof Vh) {
            Vh h = (Vh) vh;
            h.boundFav = fav;
            h.fav.setImageResource(fav ? R.drawable.ic_heart_filled : R.drawable.ic_heart);
            h.fav.setColorFilter(fav ? 0xFFFF3B30 : 0xFF7D8798);
            h.fav.setAlpha(1f);
            h.fav.setContentDescription(h.itemView.getContext().getString(
                    fav ? R.string.fav_remove : R.string.fav_add));
            h.fav.animate().cancel();
            h.fav.setScaleX(1f);
            h.fav.setScaleY(1f);
            h.fav.animate()
                    .scaleX(FAV_PULSE_PEAK)
                    .scaleY(FAV_PULSE_PEAK)
                    .alpha(1f)
                    .setDuration(FAV_PULSE_UP_MS)
                    .setInterpolator(PressAnim.FAST_OUT_SLOW_IN)
                    .withEndAction(() -> h.fav.animate()
                            .scaleX(1f)
                            .scaleY(1f)
                            .setDuration(FAV_PULSE_DOWN_MS)
                            .setInterpolator(EXPAND_INTERPOLATOR)
                            .start())
                    .start();
        }
    }

    /** Toggle the expanded section with a smooth height + fade animation. */
    public void toggleExpandedDirect(RecyclerView rv, long id) {
        boolean expand = expandedId != id;
        // Smoothly collapse any previously open card.
        if (expandedId != -1 && expandedId != id) {
            RecyclerView.ViewHolder oldVh = rv.findViewHolderForItemId(expandedId);
            if (oldVh instanceof Vh) {
                Vh old = (Vh) oldVh;
                old.boundExpanded = false;
                animateCollapse(old.expanded, old.chevron);
            }
        }
        expandedId = expand ? id : -1;
        RecyclerView.ViewHolder vh = rv.findViewHolderForItemId(id);
        if (vh instanceof Vh) {
            Vh h = (Vh) vh;
            h.boundExpanded = expand;
            // Drop any stuck pressed/focus glow on the scrubber when it (re)appears.
            h.scrubber.setPressed(false);
            h.scrubber.clearFocus();
            h.scrubber.jumpDrawablesToCurrentState();
            if (expand) {
                Take t = findTake(id);
                if (t != null) {
                    h.totalTime.setText(Take.formatDuration(t.durationMs));
                    if (t.id != playingId) {
                        h.curTime.setText(Take.formatDuration(0));
                        if (!h.tracking) h.scrubber.setProgress(0);
                    } else {
                        // A4-12: re-expanding the card that is playing (even
                        // paused) reset its readout to 00:00 while the audio
                        // kept its position.
                        long pos = progressMap != null && progressMap
                                .containsKey(t.id)
                                ? progressMap.get(t.id) : 0L;
                        h.curTime.setText(Take.formatDuration(pos));
                        if (!h.tracking) {
                            h.scrubber.setProgress((int) Math.min(SCRUB_MAX,
                                    pos * SCRUB_MAX / Math.max(1L, t.durationMs)));
                        }
                    }
                    h.btnExport.setVisibility((t.hasFile() || t.converting)
                            ? View.VISIBLE : View.GONE);
                }
                animateExpand(h.expanded, h.chevron);
            } else {
                animateCollapse(h.expanded, h.chevron);
            }
        }
    }

    private void animateExpand(final View expanded, final View chevron) {
        final View content = expanded.findViewById(R.id.expandedContent);
        Object tag = expanded.getTag();
        if (tag instanceof ValueAnimator) ((ValueAnimator) tag).cancel();
        final boolean wasVisible = expanded.getVisibility() == View.VISIBLE
                && expanded.getHeight() > 0;
        final int startH = wasVisible ? expanded.getHeight() : 0;
        final float startAlpha = wasVisible
                ? (content != null ? content.getAlpha() : expanded.getAlpha())
                : 0f;

        expanded.setVisibility(View.VISIBLE);
        if (content != null) {
            content.getLayoutParams().height = ViewGroup.LayoutParams.WRAP_CONTENT;
        }
        int widthSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED);
        if (expanded.getParent() instanceof View) {
            View parent = (View) expanded.getParent();
            int avail = parent.getWidth() - parent.getPaddingLeft() - parent.getPaddingRight();
            if (avail > 0) {
                widthSpec = View.MeasureSpec.makeMeasureSpec(avail, View.MeasureSpec.EXACTLY);
            }
        }
        expanded.measure(widthSpec,
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        final int targetH = expanded.getMeasuredHeight();
        if (targetH <= 0 || !PressAnim.areAnimatorsEnabled(expanded.getContext())) {
            expanded.getLayoutParams().height = ViewGroup.LayoutParams.WRAP_CONTENT;
            expanded.setAlpha(1f);
            if (content != null) {
                content.getLayoutParams().height = ViewGroup.LayoutParams.WRAP_CONTENT;
                content.setAlpha(1f);
                content.setTranslationY(0f);
            }
            expanded.requestLayout();
            if (chevron != null) {
                chevron.animate().cancel();
                chevron.setRotation(-12f);
                chevron.setAlpha(1f);
            }
            return;
        }
        if (content != null) {
            // Lock inner content to full natural height so SeekBar and Rename/Export/Delete pills
            // reveal cleanly behind the clipping FrameLayout without ever squashing mid-frame.
            content.getLayoutParams().height = targetH;
            content.setAlpha(startAlpha);
            content.setTranslationY(-(targetH - startH) * 0.15f);
            expanded.setAlpha(1f);
        } else {
            expanded.setAlpha(startAlpha);
        }
        expanded.getLayoutParams().height = startH;
        expanded.requestLayout();

        if (chevron != null) {
            chevron.animate().cancel();
            chevron.animate()
                    .rotation(-12f)
                    .alpha(1f)
                    .setDuration(220L)
                    .setInterpolator(PressAnim.SMOOTH_OUT)
                    .start();
        }

        ValueAnimator anim = ValueAnimator.ofInt(startH, targetH);
        anim.setDuration(240L);
        anim.setInterpolator(PressAnim.FAST_OUT_SLOW_IN);
        anim.addUpdateListener(a -> {
            int val = (int) a.getAnimatedValue();
            float frac = a.getAnimatedFraction();
            expanded.getLayoutParams().height = val;
            if (content != null) {
                content.setAlpha(startAlpha + (1f - startAlpha) * frac);
                content.setTranslationY(-(targetH - val) * 0.15f);
            } else {
                expanded.setAlpha(startAlpha + (1f - startAlpha) * frac);
            }
            expanded.requestLayout();
        });
        anim.addListener(new AnimatorListenerAdapter() {
            private boolean cancelled;
            @Override
            public void onAnimationCancel(Animator animation) {
                cancelled = true;
                if (content != null) {
                    content.getLayoutParams().height = ViewGroup.LayoutParams.WRAP_CONTENT;
                    content.setAlpha(1f);
                    content.setTranslationY(0f);
                }
            }
            @Override
            public void onAnimationEnd(Animator animation) {
                if (cancelled) return;
                expanded.getLayoutParams().height =
                        ViewGroup.LayoutParams.WRAP_CONTENT;
                expanded.setAlpha(1f);
                if (content != null) {
                    content.getLayoutParams().height = ViewGroup.LayoutParams.WRAP_CONTENT;
                    content.setAlpha(1f);
                    content.setTranslationY(0f);
                }
                expanded.requestLayout();
                expanded.setTag(null);
            }
        });
        expanded.setTag(anim);
        anim.start();
    }

    private void animateCollapse(final View expanded, final View chevron) {
        final View content = expanded.findViewById(R.id.expandedContent);
        if (chevron != null) {
            chevron.animate().cancel();
            chevron.animate()
                    .rotation(0f)
                    .alpha(0.85f)
                    .setDuration(200L)
                    .setInterpolator(PressAnim.SMOOTH_OUT)
                    .start();
        }
        if (expanded.getVisibility() != View.VISIBLE) return;
        Object tag = expanded.getTag();
        if (tag instanceof ValueAnimator) ((ValueAnimator) tag).cancel();
        final int startH = expanded.getHeight() > 0
                ? expanded.getHeight() : expanded.getMeasuredHeight();
        final float startAlpha = content != null ? content.getAlpha() : expanded.getAlpha();
        if (startH <= 0 || !PressAnim.areAnimatorsEnabled(expanded.getContext())) {
            expanded.setVisibility(View.GONE);
            expanded.getLayoutParams().height = ViewGroup.LayoutParams.WRAP_CONTENT;
            expanded.setAlpha(1f);
            if (content != null) {
                content.getLayoutParams().height = ViewGroup.LayoutParams.WRAP_CONTENT;
                content.setAlpha(1f);
                content.setTranslationY(0f);
            }
            expanded.setTag(null);
            return;
        }
        if (content != null) {
            content.getLayoutParams().height = startH;
            expanded.setAlpha(1f);
        }
        ValueAnimator anim = ValueAnimator.ofInt(startH, 0);
        anim.setDuration(200L);
        anim.setInterpolator(PressAnim.FAST_OUT_SLOW_IN);
        anim.addUpdateListener(a -> {
            int val = (int) a.getAnimatedValue();
            float frac = a.getAnimatedFraction();
            expanded.getLayoutParams().height = val;
            if (content != null) {
                content.setAlpha(startAlpha * (1f - frac));
                content.setTranslationY(-(startH - val) * 0.15f);
            } else {
                expanded.setAlpha(startAlpha * (1f - frac));
            }
            expanded.requestLayout();
        });
        anim.addListener(new AnimatorListenerAdapter() {
            private boolean cancelled;
            @Override
            public void onAnimationCancel(Animator animation) {
                cancelled = true;
                if (content != null) {
                    content.getLayoutParams().height = ViewGroup.LayoutParams.WRAP_CONTENT;
                    content.setAlpha(1f);
                    content.setTranslationY(0f);
                }
            }
            @Override
            public void onAnimationEnd(Animator animation) {
                if (cancelled) return;
                expanded.setVisibility(View.GONE);
                expanded.getLayoutParams().height =
                        ViewGroup.LayoutParams.WRAP_CONTENT;
                expanded.setAlpha(1f);
                if (content != null) {
                    content.getLayoutParams().height = ViewGroup.LayoutParams.WRAP_CONTENT;
                    content.setAlpha(1f);
                    content.setTranslationY(0f);
                }
                expanded.requestLayout();
                expanded.setTag(null);
            }
        });
        expanded.setTag(anim);
        anim.start();
    }

    /** True while the user is actively dragging this take's scrubber. */
    public boolean isTracking(long id, RecyclerView rv) {
        RecyclerView.ViewHolder vh = rv.findViewHolderForItemId(id);
        return vh instanceof Vh && ((Vh) vh).tracking;
    }

    private Take findTake(long id) {
        for (Take t : takes) {
            if (t.id == id) return t;
        }
        return null;
    }

    public void setSelection(Set<Long> selected, boolean mode) {
        Set<Long> copy = new HashSet<>(selected);
        boolean wasMode = this.selectionMode;
        boolean modeChanged = wasMode != mode;
        boolean contentChanged = !this.selected.equals(copy);
        this.selected = copy;
        this.selectionMode = mode;
        // Any change — mode flip, single toggle, or select-all — rebinds every
        // visible row, so badges, backgrounds and the shrink always converge
        // on the tapped state in one pass. No walk-then-rebind double driver,
        // so effects can never land a tap late or on the wrong card.
        if (modeChanged || contentChanged) {
            animateSelectionBind = true;
            selectionModeJustEntered = !wasMode && mode;
            selectionModeJustExited = wasMode && !mode;
            if (takes != null && !takes.isEmpty()) {
                notifyItemRangeChanged(0, takes.size(), PAYLOAD_SELECTION);
            } else {
                notifyDataSetChanged();
            }
        }
    }

    private void applySelectionScale(Vh h, boolean isSel) {
        float target = isSel ? SEL_SCALE : 1f;
        View card = h.cardRoot;
        // Bind instantaneously during scrolling/recycling so list flings stay
        // 60/120fps; glide smoothly only when visible cards respond to a
        // selection toggle.
        card.animate().cancel();
        if (!animateSelectionBind || !card.isLaidOut()
                || (Math.abs(card.getScaleX() - target) < 0.002f
                        && Math.abs(card.getScaleY() - target) < 0.002f)) {
            card.setScaleX(target);
            card.setScaleY(target);
            return;
        }
        card.animate()
                .scaleX(target).scaleY(target)
                .setDuration(180L)
                .setInterpolator(EXPAND_INTERPOLATOR)
                .start();
    }

    private void notifyForId(long id) {
        notifyForId(id, null);
    }

    private void notifyForId(long id, @Nullable Object payload) {
        if (id == -1) return;
        for (int i = 0; i < takes.size(); i++) {
            if (takes.get(i).id == id) {
                if (payload != null) {
                    notifyItemChanged(i, payload);
                } else {
                    notifyItemChanged(i);
                }
                return;
            }
        }
    }

    @NonNull
    @Override
    public Vh onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        View v = LayoutInflater.from(parent.getContext())
                .inflate(R.layout.item_take, parent, false);
        Vh holder = new Vh(v);
        // Press feedback on everything tappable (scrubber excluded — it drags).
        // Icons get the softer variant so they give without flashing; the card
        // uses a ripple foreground so it never fights the selection scale.
        AccessibilityDelegateCompat buttonRoleDelegate = new AccessibilityDelegateCompat() {
            @Override
            public void onInitializeAccessibilityNodeInfo(@NonNull View host,
                                                          @NonNull AccessibilityNodeInfoCompat info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setClassName(Button.class.getName());
            }
        };
        ViewCompat.setAccessibilityDelegate(holder.fav, buttonRoleDelegate);
        ViewCompat.setAccessibilityDelegate(holder.playBtn, buttonRoleDelegate);
        ViewCompat.setAccessibilityDelegate(holder.chevron, buttonRoleDelegate);
        ViewCompat.setAccessibilityDelegate(holder.btnRename, buttonRoleDelegate);
        ViewCompat.setAccessibilityDelegate(holder.btnExport, buttonRoleDelegate);
        ViewCompat.setAccessibilityDelegate(holder.btnDelete, buttonRoleDelegate);
        ViewCompat.setAccessibilityDelegate(holder.cardRoot, new AccessibilityDelegateCompat() {
            @Override
            public void onInitializeAccessibilityNodeInfo(
                    @NonNull View host,
                    @NonNull AccessibilityNodeInfoCompat info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                if (selectionMode) {
                    info.setClassName(android.widget.CheckBox.class.getName());
                    info.setCheckable(true);
                    info.setChecked(host.isSelected());
                } else {
                    Context ctx = host.getContext();
                    boolean isExpanded = holder.boundExpanded;
                    info.setStateDescription(ctx.getString(
                            isExpanded ? R.string.a11y_expanded : R.string.a11y_collapsed));
                    info.addAction(isExpanded
                            ? AccessibilityNodeInfoCompat.ACTION_COLLAPSE
                            : AccessibilityNodeInfoCompat.ACTION_EXPAND);
                }
            }

            @Override
            public boolean performAccessibilityAction(
                    @NonNull View host,
                    int action,
                    @Nullable android.os.Bundle args) {
                if (!selectionMode
                        && (action == AccessibilityNodeInfoCompat.ACTION_EXPAND
                                || action == AccessibilityNodeInfoCompat.ACTION_COLLAPSE)) {
                    return host.performClick();
                }
                return super.performAccessibilityAction(host, action, args);
            }
        });
        PressAnim.applySoft(holder.fav, 0.92f);
        PressAnim.applySoft(holder.chevron, 0.92f);
        PressAnim.applySoft(holder.playBtn, 0.94f);
        PressAnim.apply(holder.btnRename);
        PressAnim.apply(holder.btnExport);
        PressAnim.apply(holder.btnDelete);
        return holder;
    }

    @Override
    public void onBindViewHolder(@NonNull Vh h, int position, @NonNull List<Object> payloads) {
        if (payloads.isEmpty()) {
            super.onBindViewHolder(h, position, payloads);
            return;
        }
        Take t = takes.get(position);
        h.boundExpanded = t.id == expandedId;
        boolean playing = t.id == playingId;
        boolean isSel = selectionMode && selected.contains(t.id);
        if (payloads.size() == 1 && payloads.get(0) == PAYLOAD_PLAY_STATE) {
            int iconRes = (playing && !paused) ? R.drawable.ic_pause : R.drawable.ic_play;
            int cdRes = (playing && !paused) ? R.string.cd_pause : R.string.cd_play;
            animatePlayIcon(h, iconRes, cdRes);
            h.cardRoot.setSelected(isSel);
            applyCardVisualState(h, playing, paused, isSel, true);
            return;
        }
        if (payloads.size() == 1 && payloads.get(0) == PAYLOAD_META) {
            h.title.setText(t.title);
            boolean hasFormat = t.format != null && !t.format.trim().isEmpty();
            if (t.converting) {
                h.meta.setText(h.itemView.getContext().getString(
                        R.string.conv_card_status, t.convFormat, t.convProgress));
                if (h.convStatus != null) {
                    h.convStatus.setText(h.itemView.getContext().getString(
                            R.string.conv_card_status, t.convFormat, t.convProgress));
                }
                if (h.convProgress != null) {
                    h.convProgress.setProgress(t.convProgress);
                }
            } else {
                Context ctx = h.itemView.getContext();
                h.meta.setText(ctx.getString(
                        R.string.take_meta_dot_fmt,
                        Take.formatDuration(t.durationMs),
                        Take.formatDate(ctx, t.timestamp)));
            }
            h.formatBadge.setVisibility(hasFormat ? View.VISIBLE : View.GONE);
            h.formatBadge.setText(hasFormat ? t.format : "");
            h.fav.setVisibility(t.converting ? View.GONE : View.VISIBLE);
            h.fav.setImageResource(t.favorite ? R.drawable.ic_heart_filled : R.drawable.ic_heart);
            h.fav.setAlpha(1f);
            h.fav.setColorFilter(t.favorite ? 0xFFFF3B30 : 0xFF7D8798);
            h.fav.setContentDescription(h.itemView.getContext().getString(
                    t.favorite ? R.string.fav_remove : R.string.fav_add));
            h.boundFav = t.favorite;
            return;
        }
        onBindViewHolder(h, position);
    }

    @Override
    public void onBindViewHolder(@NonNull Vh h, int position) {
        Take t = takes.get(position);
        boolean expanded = t.id == expandedId;
        h.boundExpanded = expanded;
        boolean playing = t.id == playingId;
        boolean isSel = selectionMode && selected.contains(t.id);
        h.cardRoot.setSelected(isSel);

        int effectiveWidthDp = paneWidthDp > 0
                ? paneWidthDp
                : h.itemView.getResources().getConfiguration().screenWidthDp;
        applyResponsiveCardMetrics(h, effectiveWidthDp < 380);
        applyCardVisualState(h, playing, paused, isSel, animateSelectionBind);

        // Smooth scale + fade reveal/dismiss on selectBadge when entering,
        // exiting, or toggling multi-select mode.
        float targetBadgeAlpha = 1.0f;
        h.selectBadge.animate().cancel();
        if (animateSelectionBind && selectionModeJustEntered && h.cardRoot.isLaidOut()) {
            h.selectBadge.setImageResource(isSel ? R.drawable.ic_checked : R.drawable.bg_select_ring);
            h.selectBadge.setColorFilter(isSel ? 0xFFFF3B30 : 0xFF7D8798);
            PressAnim.reveal(h.selectBadge, 0.6f, targetBadgeAlpha, 180L);
        } else if (animateSelectionBind && selectionModeJustExited && h.cardRoot.isLaidOut()
                && h.selectBadge.getVisibility() == View.VISIBLE) {
            h.selectBadge.animate()
                    .alpha(0f)
                    .scaleX(0.6f)
                    .scaleY(0.6f)
                    .setDuration(150L)
                    .setInterpolator(PressAnim.FAST_OUT_SLOW_IN)
                    .withEndAction(() -> {
                        if (!selectionMode) {
                            h.selectBadge.setVisibility(View.GONE);
                            h.selectBadge.setScaleX(1f);
                            h.selectBadge.setScaleY(1f);
                            h.selectBadge.setAlpha(1f);
                        }
                    })
                    .start();
        } else if (animateSelectionBind && selectionMode && h.boundSelected != isSel
                && h.cardRoot.isLaidOut()) {
            h.selectBadge.setVisibility(View.VISIBLE);
            h.selectBadge.setImageResource(isSel ? R.drawable.ic_checked : R.drawable.bg_select_ring);
            h.selectBadge.setColorFilter(isSel ? 0xFFFF3B30 : 0xFF7D8798);
            float startScale = isSel ? 0.72f : 1.08f;
            h.selectBadge.setScaleX(startScale);
            h.selectBadge.setScaleY(startScale);
            h.selectBadge.animate()
                    .alpha(targetBadgeAlpha)
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(180L)
                    .setInterpolator(EXPAND_INTERPOLATOR)
                    .start();
        } else {
            h.selectBadge.setVisibility(selectionMode ? View.VISIBLE : View.GONE);
            h.selectBadge.setImageResource(isSel ? R.drawable.ic_checked : R.drawable.bg_select_ring);
            h.selectBadge.setColorFilter(isSel ? 0xFFFF3B30 : 0xFF7D8798);
            h.selectBadge.setAlpha(targetBadgeAlpha);
            h.selectBadge.setScaleX(1f);
            h.selectBadge.setScaleY(1f);
        }
        h.boundSelected = isSel;
        h.boundSelectionMode = selectionMode;

        // Deterministic selection shrink. Every bind converges the card to the
        // exact scale its selection state demands, so recycled holders can
        // never carry a stale size.
        applySelectionScale(h, isSel);
        if (animateSelectionBind) {
            h.itemView.post(() -> {
                animateSelectionBind = false;
                selectionModeJustEntered = false;
                selectionModeJustExited = false;
            });
        }

        // One-shot staggered entrance (180ms alpha + 8dp rise) on initial load
        // and filter/sort switches; cleared immediately after visible binds so
        // normal scrolling never re-triggers it.
        h.itemView.animate().cancel();
        if (animateNextEntrance && position < ENTRANCE_MAX_CARDS) {
            float risePx = ENTRANCE_RISE_DP
                    * h.itemView.getResources().getDisplayMetrics().density;
            long delay = position * ENTRANCE_STAGGER_MS;
            h.itemView.setAlpha(0f);
            h.itemView.setTranslationY(risePx);
            h.itemView.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .setStartDelay(delay)
                    .setDuration(ENTRANCE_MS)
                    .setInterpolator(EXPAND_INTERPOLATOR)
                    .start();
            h.itemView.post(() -> animateNextEntrance = false);
        } else {
            h.itemView.setAlpha(1f);
            h.itemView.setTranslationY(0f);
            if (animateNextEntrance) {
                h.itemView.post(() -> animateNextEntrance = false);
            }
        }

        h.title.setText(t.title);
        boolean hasFormat = t.format != null && !t.format.trim().isEmpty();
        if (t.converting) {
            h.meta.setText(h.itemView.getContext().getString(
                    R.string.conv_card_status, t.convFormat, t.convProgress));
        } else {
            Context ctx = h.itemView.getContext();
            h.meta.setText(ctx.getString(
                    R.string.take_meta_dot_fmt,
                    Take.formatDuration(t.durationMs),
                    Take.formatDate(ctx, t.timestamp)));
        }
        h.formatBadge.setVisibility(hasFormat ? View.VISIBLE : View.GONE);
        h.formatBadge.setText(hasFormat ? t.format : "");

        int playRes = (playing && !paused) ? R.drawable.ic_pause : R.drawable.ic_play;
        h.play.animate().cancel();
        h.play.setAlpha(1f);
        h.play.setScaleX(1f);
        h.play.setScaleY(1f);
        h.play.setRotation(0f);
        h.play.setImageResource(playRes);
        h.boundPlayRes = playRes;
        String playCd = h.itemView.getContext().getString(
                playing && !paused ? R.string.cd_pause : R.string.cd_play);
        h.playBtn.setContentDescription(playCd);
        h.play.setContentDescription(playCd);

        // Professional heart: outline idle, filled red favorite.
        // Converting rows have no stored row to favorite: hide the control.
        h.fav.animate().cancel();
        h.fav.setScaleX(1f);
        h.fav.setScaleY(1f);
        h.fav.setVisibility(t.converting ? View.GONE : View.VISIBLE);
        h.fav.setImageResource(t.favorite ? R.drawable.ic_heart_filled : R.drawable.ic_heart);
        h.fav.setAlpha(1f);
        h.fav.setColorFilter(t.favorite ? 0xFFFF3B30 : 0xFF7D8798);
        h.fav.setContentDescription(h.itemView.getContext().getString(
                t.favorite ? R.string.fav_remove : R.string.fav_add));
        h.boundFav = t.favorite;

        // Header edit shortcut (replaces the old expand chevron; tapping the
        // card itself still expands/collapses, so nothing is lost).
        h.chevron.animate().cancel();
        h.chevron.setImageResource(R.drawable.ic_pencil);
        h.chevron.setRotation(expanded ? -12f : 0f);
        h.chevron.setAlpha(1f);
        h.chevron.setColorFilter((t.hasFile() || t.converting)
                ? (expanded ? 0xFFF4F6FA : 0xFFCBD5E1) : 0xFF7D8798);
        h.chevron.setContentDescription(
                h.itemView.getContext().getString(R.string.cd_edit));

        // Instant state binding for expanded panel on recycle/bind (60/120fps scroll).
        Object pending = h.expanded.getTag();
        if (pending instanceof ValueAnimator) ((ValueAnimator) pending).cancel();
        h.expanded.setTag(null);
        h.expanded.getLayoutParams().height = ViewGroup.LayoutParams.WRAP_CONTENT;
        h.expanded.setAlpha(1f);
        if (h.expandedContent != null) {
            h.expandedContent.getLayoutParams().height = ViewGroup.LayoutParams.WRAP_CONTENT;
            h.expandedContent.setAlpha(1f);
            h.expandedContent.setTranslationY(0f);
        }
        h.expanded.setVisibility(expanded ? View.VISIBLE : View.GONE);
        // Detach first: setProgress() on a rebound holder fires the PREVIOUS
        // take's listener, which wrote the old take's position (and seeked it).
        h.scrubber.setOnSeekBarChangeListener(null);
        if (expanded) {
            h.totalTime.setText(Take.formatDuration(t.durationMs));
            long shown = playing ? progressMap.getOrDefault(t.id, 0L) : 0L;
            if (!h.tracking) {
                h.curTime.setText(Take.formatDuration(shown));
                h.scrubber.setProgress(t.durationMs <= 0 ? 0
                        : (int) (shown * SCRUB_MAX / t.durationMs));
            }
        }
        // Conversion chrome is bound on every pass — expanding only animates
        // visibility, it never rebinds, so expanded-only state set here
        // would otherwise show whatever a recycled holder carried. The
        // progress stays visible even collapsed so conversions read at a
        // glance; only rename is ever hidden (no stored row to rename).
        h.btnExport.setVisibility((t.hasFile() || t.converting)
                ? View.VISIBLE : View.GONE);
        // Renaming is a pure metadata change, so it is safe while the take
        // converts: the worker inserts the finished file under this title.
        h.btnRename.setVisibility(View.VISIBLE);
        // The card meta line already carries the conversion status in both
        // collapsed and expanded states; the expanded-only convStatus view
        // would print the same text a second time.
        h.convStatus.setVisibility(View.GONE);
        h.convStatus.setText("");
        h.convProgress.setVisibility(t.converting ? View.VISIBLE : View.GONE);
        h.convProgress.setProgress(t.converting ? t.convProgress : 0);

        h.cardRoot.setOnClickListener(v -> listener.onCardClick(t));
        h.cardRoot.setOnLongClickListener(v -> {
            listener.onCardLongPress(t);
            return true;
        });
        h.playBtn.setOnClickListener(v -> listener.onPlay(t));
        h.fav.setOnClickListener(v -> listener.onFavorite(t));
        h.chevron.setOnClickListener(v -> listener.onEdit(t));
        h.btnRename.setOnClickListener(v -> listener.onRename(t));
        h.btnExport.setOnClickListener(v -> listener.onExport(t));
        int deleteLabelRes = t.converting
                ? R.string.conv_cancel : R.string.action_delete;
        String deleteLabel = h.itemView.getContext().getString(deleteLabelRes);
        if (h.btnDeleteLabel != null) {
            h.btnDeleteLabel.setText(deleteLabel);
        }
        h.btnDelete.setContentDescription(deleteLabel);
        h.btnDelete.setOnClickListener(v -> {
            if (t.converting) listener.onCancelConversion(t);
            else listener.onDelete(t);
        });

        h.scrubber.setOnSeekBarChangeListener(null);
        h.scrubber.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar s, int progress, boolean fromUser) {
                if (!fromUser) return;
                long pos = t.durationMs * progress / SCRUB_MAX;
                h.curTime.setText(Take.formatDuration(pos));
                if (!h.tracking) {
                    listener.onSeek(t, pos);
                }
            }

            @Override public void onStartTrackingTouch(SeekBar s) {
                h.tracking = true;
            }

            @Override public void onStopTrackingTouch(SeekBar s) {
                h.tracking = false;
                long pos = t.durationMs * s.getProgress() / SCRUB_MAX;
                listener.onSeek(t, pos);
            }
        });
    }

    private void applyCardVisualState(Vh h, boolean playing, boolean isPaused,
                                      boolean isSel, boolean animateVisuals) {
        Context ctx = h.itemView.getContext();
        boolean selChanged = h.boundSelected != isSel;
        boolean playChanged = h.boundPlaying != playing || h.boundPaused != isPaused;
        boolean shouldAnimate = animateVisuals
                && h.cardRoot.isLaidOut()
                && PressAnim.areAnimatorsEnabled(ctx)
                && (selChanged || playChanged);

        Drawable toCardBg = isSel
                ? ContextCompat.getDrawable(ctx, R.drawable.bg_card_selected)
                : (playing ? createPlayingCardBg(ctx, isPaused)
                        : ContextCompat.getDrawable(ctx, R.drawable.bg_card));
        if (shouldAnimate && toCardBg != null && h.cardRoot.getBackground() != null) {
            PressAnim.crossfadeBackground(h.cardRoot, h.cardRoot.getBackground(), toCardBg, 200);
        } else if (isSel) {
            h.cardRoot.setBackgroundResource(R.drawable.bg_card_selected);
        } else if (playing) {
            h.cardRoot.setBackground(createPlayingCardBg(ctx, isPaused));
        } else {
            h.cardRoot.setBackgroundResource(R.drawable.bg_card);
        }

        Drawable toPlayBg = (playing && !isPaused)
                ? ContextCompat.getDrawable(ctx, R.drawable.fab_core)
                : (playing ? createPausedPlayBtnBg(ctx)
                        : ContextCompat.getDrawable(ctx, R.drawable.bg_round_btn));
        if (shouldAnimate && playChanged && toPlayBg != null && h.playBtn.getBackground() != null) {
            PressAnim.crossfadeBackground(h.playBtn, h.playBtn.getBackground(), toPlayBg, 200);
        } else if (playing && !isPaused) {
            h.playBtn.setBackgroundResource(R.drawable.fab_core);
        } else if (playing) {
            h.playBtn.setBackground(createPausedPlayBtnBg(ctx));
        } else {
            h.playBtn.setBackgroundResource(R.drawable.bg_round_btn);
        }

        int targetTitleColor = playing
                ? 0xFFFFFFFF
                : ContextCompat.getColor(ctx, R.color.text_primary);
        int targetTimeColor = playing
                ? ContextCompat.getColor(ctx, R.color.record_bright)
                : ContextCompat.getColor(ctx, R.color.text_secondary);
        if (shouldAnimate && h.boundPlaying != playing) {
            PressAnim.animateTextColor(h.title, targetTitleColor, 200L);
            PressAnim.animateTextColor(h.curTime, targetTimeColor, 200L);
        } else {
            h.title.setTextColor(targetTitleColor);
            h.curTime.setTextColor(targetTimeColor);
        }
        h.boundPlaying = playing;
        h.boundPaused = isPaused;
    }

    private Drawable createPlayingCardBg(Context ctx, boolean isPaused) {
        float d = ctx.getResources().getDisplayMetrics().density;
        GradientDrawable gd = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{isPaused ? 0xFF1C1A24 : 0xFF21181F,
                        isPaused ? 0xFF14161F : 0xFF15131B});
        gd.setCornerRadius(20f * d);
        gd.setStroke(Math.max(1, Math.round(1.25f * d)),
                isPaused ? 0x55FF3B30 : 0x99FF3B30);
        return gd;
    }

    private Drawable createPausedPlayBtnBg(Context ctx) {
        float d = ctx.getResources().getDisplayMetrics().density;
        GradientDrawable gd = new GradientDrawable();
        gd.setShape(GradientDrawable.OVAL);
        gd.setColor(0x26FF3B30);
        gd.setStroke(Math.max(1, Math.round(1f * d)), 0x88FF3B30);
        return gd;
    }

    private void applyResponsiveCardMetrics(Vh h, boolean compact) {
        if (h.boundCompact != null && h.boundCompact == compact) return;
        h.boundCompact = compact;
        float d = h.itemView.getResources().getDisplayMetrics().density;
        int marginH = Math.round((compact ? 10f : 16f) * d);
        int padH = Math.round((compact ? 10f : 14f) * d);
        int padV = Math.round((compact ? 10f : 12f) * d);
        ViewGroup.LayoutParams rootLp = h.cardRoot.getLayoutParams();
        if (rootLp instanceof ViewGroup.MarginLayoutParams) {
            ViewGroup.MarginLayoutParams mlp = (ViewGroup.MarginLayoutParams) rootLp;
            if (mlp.getMarginStart() != marginH || mlp.getMarginEnd() != marginH) {
                mlp.setMarginStart(marginH);
                mlp.setMarginEnd(marginH);
                h.cardRoot.setLayoutParams(mlp);
            }
        }
        h.cardRoot.setPadding(padH, padV, padH, padV);

        int playSize = Math.round(48f * d);
        ViewGroup.LayoutParams playLp = h.playBtn.getLayoutParams();
        if (playLp != null && (playLp.width != playSize || playLp.height != playSize)) {
            playLp.width = playSize;
            playLp.height = playSize;
            h.playBtn.setLayoutParams(playLp);
        }

        int actSize = Math.round(48f * d);
        int actPad = Math.round((compact ? 14f : 13f) * d);
        for (View act : new View[]{h.fav, h.chevron}) {
            ViewGroup.LayoutParams lp = act.getLayoutParams();
            if (lp != null && (lp.width != actSize || lp.height != actSize)) {
                lp.width = actSize;
                lp.height = actSize;
                act.setLayoutParams(lp);
            }
            act.setPadding(actPad, actPad, actPad, actPad);
        }

        int expPadH = Math.round((compact ? 5f : 10f) * d);
        int expPadV = Math.round((compact ? 8f : 10f) * d);
        for (View btn : new View[]{h.btnRename, h.btnExport, h.btnDelete}) {
            btn.setPadding(expPadH, expPadV, expPadH, expPadV);
        }
    }

    @Override
    public int getItemCount() {
        return takes.size();
    }

    /** Direct conversion-progress paint without rebind. */
    public void paintConvProgress(RecyclerView list, long id, int pct,
                                  String status) {
        int clamped = Math.max(0, Math.min(100, pct));
        Take t = findTake(id);
        if (t == null || !t.converting) return;
        t.convProgress = clamped;
        if (status != null) t.dateLabel = status;
        if (list == null) return;
        RecyclerView.ViewHolder vh = list.findViewHolderForItemId(id);
        if (vh instanceof Vh) {
            Vh h = (Vh) vh;
            if (h.convProgress != null) {
                h.convProgress.setVisibility(View.VISIBLE);
                h.convProgress.setProgress(clamped);
            }
            if (status != null) {
                if (h.convStatus != null) h.convStatus.setText(status);
                if (h.meta != null) h.meta.setText(status);
            }
        } else {
            notifyForId(id);
        }
    }

    /** Direct progress paint without rebind (called ~10x/sec while playing). */
    public void paintProgress(RecyclerView list, long id, long posMs) {
        if (id != -1) progressMap.put(id, posMs);
        if (list == null) return;
        RecyclerView.ViewHolder vh = list.findViewHolderForItemId(id);
        if (vh instanceof Vh) {
            ((Vh) vh).applyProgress(posMs);
        }
    }

    /**
     * Set the stored position for a take (e.g. 0 when (re)starting playback)
     * so a rebind never snaps to a stale near-end value. Also paints it live
     * when the holder is visible and the user isn't dragging.
     */
    public void setProgress(RecyclerView list, long id, long posMs) {
        progressMap.put(id, posMs);
        if (list == null) return;
        RecyclerView.ViewHolder vh = list.findViewHolderForItemId(id);
        if (vh instanceof Vh && !((Vh) vh).tracking) {
            ((Vh) vh).applyProgress(posMs);
        }
    }

    public class Vh extends RecyclerView.ViewHolder {
        final View cardRoot;
        final ImageView selectBadge;
        final View playBtn;
        final ImageView play;
        final TextView title;
        final TextView meta;
        final TextView formatBadge;
        final ImageView fav;
        final ImageView chevron;
        final ViewGroup expanded;
        final View expandedContent;
        final TextView curTime;
        final TextView totalTime;
        final SeekBar scrubber;
        final View btnRename;
        final View btnExport;
        final View btnDelete;
        final TextView btnDeleteLabel;
        final TextView convStatus;
        final android.widget.ProgressBar convProgress;
        boolean tracking = false;
        int boundPlayRes = 0;
        boolean boundFav = false;
        boolean boundExpanded = false;
        boolean boundSelected = false;
        boolean boundSelectionMode = false;
        boolean boundPlaying = false;
        boolean boundPaused = false;
        Boolean boundCompact = null;

        Vh(@NonNull View itemView) {
            super(itemView);
            cardRoot = itemView.findViewById(R.id.cardRoot);
            selectBadge = itemView.findViewById(R.id.selectBadge);
            playBtn = itemView.findViewById(R.id.playBtn);
            play = itemView.findViewById(R.id.playIcon);
            title = itemView.findViewById(R.id.takeTitle);
            meta = itemView.findViewById(R.id.takeMeta);
            formatBadge = itemView.findViewById(R.id.formatBadge);
            fav = itemView.findViewById(R.id.favIcon);
            chevron = itemView.findViewById(R.id.chevron);
            expanded = itemView.findViewById(R.id.expanded);
            expandedContent = itemView.findViewById(R.id.expandedContent);
            curTime = itemView.findViewById(R.id.curTime);
            totalTime = itemView.findViewById(R.id.totalTime);
            scrubber = itemView.findViewById(R.id.scrubber);
            btnRename = itemView.findViewById(R.id.btnRename);
            btnExport = itemView.findViewById(R.id.btnExport);
            btnDelete = itemView.findViewById(R.id.btnDelete);
            TextView deleteTv = null;
            if (btnDelete instanceof TextView) {
                deleteTv = (TextView) btnDelete;
            } else if (btnDelete instanceof ViewGroup) {
                ViewGroup vg = (ViewGroup) btnDelete;
                for (int i = 0; i < vg.getChildCount(); i++) {
                    View child = vg.getChildAt(i);
                    if (child instanceof TextView) {
                        deleteTv = (TextView) child;
                        break;
                    }
                }
            }
            btnDeleteLabel = deleteTv;
            convStatus = itemView.findViewById(R.id.convStatus);
            convProgress = itemView.findViewById(R.id.convProgress);
        }

        void applyProgress(long posMs) {
            int pos = getBindingAdapterPosition();
            if (pos == RecyclerView.NO_POSITION || pos < 0
                    || pos >= takes.size()) {
                return;
            }
            Take t = takes.get(pos);
            progressMap.put(t.id, posMs);
            if (tracking) return;
            if (t.durationMs > 0 && scrubber != null) {
                // Clamp so completion always lands exactly on the end.
                int p = (int) (posMs * SCRUB_MAX / t.durationMs);
                scrubber.setProgress(Math.min(p, SCRUB_MAX));
            }
            if (curTime != null) curTime.setText(Take.formatDuration(posMs));
        }
    }
}

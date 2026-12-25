package com.gallerymata.app;

import android.app.Activity;
import android.app.RecoverableSecurityException;
import android.content.ContentValues;
import android.content.IntentSender;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;
import android.util.Log;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;

/** Moves files between folders with the user's approval and journals every success for undo. */
final class MediaMover {
    /** Platform limit for one approval request. */
    static final int MAX_ITEMS = 2000;
    private static final int REQUEST_BATCH = 120;
    private static final int REQUEST_SINGLE = 121;

    interface Listener {
        void onMoveFinished(int moved, int total, boolean undo);
        void onMoveCancelled();
    }

    static final class Plan {
        final Uri uri;
        final String from;
        final String to;

        Plan(Uri uri, String from, String to) {
            this.uri = uri;
            this.from = from;
            this.to = to;
        }
    }

    private final Activity activity;
    private final FeatureStore store;
    private final ExecutorService worker;
    private final Listener listener;

    private List<Plan> plans;
    private long batch;
    private boolean undo;
    private int moved;
    private int next;

    MediaMover(Activity activity, FeatureStore store, ExecutorService worker, Listener listener) {
        this.activity = activity;
        this.store = store;
        this.worker = worker;
        this.listener = listener;
    }

    boolean isBusy() { return plans != null; }

    void move(List<Plan> requested) { start(requested, store.nextBatchId(), false); }

    void undo(List<FeatureStore.MoveRecord> records) {
        List<Plan> back = new ArrayList<>();
        for (FeatureStore.MoveRecord record : records) {
            back.add(new Plan(Uri.parse(record.uri), record.newPath, record.oldPath));
        }
        start(back, records.get(0).batchId, true);
    }

    private void start(List<Plan> requested, long batchId, boolean isUndo) {
        if (isBusy()) return;
        plans = requested;
        batch = batchId;
        undo = isUndo;
        moved = 0;
        next = 0;
        if (Build.VERSION.SDK_INT < 30) {
            moveNextApi29(false);
            return;
        }
        List<Uri> uris = new ArrayList<>();
        for (Plan plan : plans) uris.add(plan.uri);
        try {
            launch(MediaStore.createWriteRequest(activity.getContentResolver(), uris).getIntentSender(), REQUEST_BATCH);
        } catch (Exception error) {
            Log.w("GalleryMata", "Write request failed", error);
            finish();
        }
    }

    boolean onActivityResult(int requestCode, int resultCode) {
        if (requestCode != REQUEST_BATCH && requestCode != REQUEST_SINGLE) return false;
        if (plans == null) return true; // The activity was recreated while the dialog was open.
        boolean approved = resultCode == Activity.RESULT_OK;
        if (requestCode == REQUEST_SINGLE) {
            if (!approved) next++;
            moveNextApi29(approved);
        } else if (approved) {
            worker.execute(() -> {
                for (Plan plan : plans) tryApply(plan);
                activity.runOnUiThread(this::finish);
            });
        } else {
            plans = null;
            listener.onMoveCancelled();
        }
        return true;
    }

    private void tryApply(Plan plan) {
        try {
            apply(plan);
        } catch (Exception error) {
            Log.w("GalleryMata", "Cannot move " + plan.uri + " to " + plan.to, error);
        }
    }

    private void apply(Plan plan) {
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, plan.to);
        if (activity.getContentResolver().update(plan.uri, values, null, null) <= 0) return;
        moved++;
        if (undo) store.markUndone(batch, plan.uri.toString());
        else store.recordMove(batch, plan.uri.toString(), plan.from, plan.to);
    }

    /** Android 10 has no batch approval: each file may ask on its own. */
    private void moveNextApi29(boolean approved) {
        worker.execute(() -> {
            boolean retry = approved;
            while (next < plans.size()) {
                Plan plan = plans.get(next);
                try {
                    apply(plan);
                } catch (RecoverableSecurityException needsApproval) {
                    if (!retry) {
                        activity.runOnUiThread(() -> {
                            try {
                                launch(needsApproval.getUserAction().getActionIntent().getIntentSender(), REQUEST_SINGLE);
                            } catch (IntentSender.SendIntentException error) {
                                next++;
                                moveNextApi29(false);
                            }
                        });
                        return;
                    }
                } catch (Exception error) {
                    Log.w("GalleryMata", "Cannot move " + plan.uri, error);
                }
                retry = false;
                next++;
            }
            activity.runOnUiThread(this::finish);
        });
    }

    private void launch(IntentSender sender, int request) throws IntentSender.SendIntentException {
        activity.startIntentSenderForResult(sender, request, null, 0, 0, 0);
    }

    private void finish() {
        int total = plans.size();
        plans = null;
        listener.onMoveFinished(moved, total, undo);
    }
}

package com.gallerymata.app;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.MediaStore;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Gallery grid; selecting pictures reveals recent folders to move to, or sorts them automatically. */
public final class MainActivity extends Activity implements MediaMover.Listener, PhotoGrid.Listener {
    private static final int REQUEST_MEDIA = 110;
    private static final int RECENT_FOLDERS = 12;
    private static final String PREF_INCLUDED = "sort_included";
    private static final String PREF_EXCLUDED = "sort_excluded";
    private static final String PREF_QUICK_MOVE_ASKED = "quick_move_asked";

    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final ExecutorService analysis = Executors.newSingleThreadExecutor();
    /** Bumped to stop whatever the analysis thread is doing. */
    private final AtomicInteger analysisRun = new AtomicInteger();
    private final List<Album> albums = new ArrayList<>();
    private List<String> recentPaths = new ArrayList<>();

    private FeatureStore store;
    private AlbumRepository repository;
    private ClassifierEngine engine;
    private MediaMover mover;
    private Thumbnails thumbnails;
    private static final String PREF_COLUMNS = "grid_columns";
    private SharedPreferences preferences;

    private String folderPath; // null shows every folder
    private boolean analysing;
    private ReviewAdapter review;

    private TextView title;
    private TextView leftAction;
    private TextView rightAction;
    private FrameLayout body;
    private PhotoGrid grid;
    private ListView reviewList;
    private TextView message;
    private TextView accessBar;
    private boolean askedThisSession;
    private LinearLayout movePanel;
    private LinearLayout folderStrip;
    private LinearLayout progressPanel;
    private ProgressBar progressBar;
    private TextView progressText;
    private TextView reviewMove;
    private LinearLayout snackbar;
    private TextView snackbarText;
    private final Runnable hideSnackbar = () -> snackbar.setVisibility(View.GONE);

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        preferences = getPreferences(MODE_PRIVATE);
        store = new FeatureStore(this);
        repository = new AlbumRepository(this);
        engine = new ClassifierEngine(getApplicationContext(), store);
        thumbnails = new Thumbnails(this);
        mover = new MediaMover(this, store, io, this);
        buildUi();
    }

    @Override protected void onResume() {
        super.onResume();
        if (hasMediaAccess() && !mover.isBusy() && !analysing && review == null) reload();
        else refresh();
    }

    @Override protected void onDestroy() {
        analysisRun.incrementAndGet();
        analysis.execute(engine::close);
        analysis.shutdown();
        io.shutdown(); // Lets a running move finish and be journalled.
        thumbnails.close();
        super.onDestroy();
    }

    @Override public void onBackPressed() {
        if (analysing) cancelAnalysis();
        else if (review != null) closeReview();
        else if (grid.selectedCount() > 0) grid.clearSelection();
        else if (folderPath != null) openFolder(null);
        else super.onBackPressed();
    }

    // ---- Permissions ----

    private boolean granted(String permission) {
        return checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
    }

    private boolean hasMediaAccess() {
        if (Build.VERSION.SDK_INT < 33) return granted(Manifest.permission.READ_EXTERNAL_STORAGE);
        return granted(Manifest.permission.READ_MEDIA_IMAGES) || granted(Manifest.permission.READ_MEDIA_VIDEO)
                || (Build.VERSION.SDK_INT >= 34 && granted(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED));
    }

    /** Android 14+ also offers "selected photos only", which leaves the gallery almost empty. */
    private boolean hasPartialAccess() {
        return Build.VERSION.SDK_INT >= 34 && hasMediaAccess()
                && !(granted(Manifest.permission.READ_MEDIA_IMAGES) && granted(Manifest.permission.READ_MEDIA_VIDEO));
    }

    private void requestMediaAccess() {
        List<String> wanted = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 33) {
            wanted.add(Manifest.permission.READ_MEDIA_IMAGES);
            wanted.add(Manifest.permission.READ_MEDIA_VIDEO);
        } else {
            wanted.add(Manifest.permission.READ_EXTERNAL_STORAGE);
        }
        if (Build.VERSION.SDK_INT >= 34) wanted.add(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED);
        wanted.add(Manifest.permission.ACCESS_MEDIA_LOCATION);
        requestPermissions(wanted.toArray(new String[0]), REQUEST_MEDIA);
    }

    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (hasMediaAccess()) reload();
        else refresh();
    }

    /** With this system setting on, Android stops asking for approval on every move. */
    private void offerQuickMove() {
        if (Build.VERSION.SDK_INT < 31 || MediaStore.canManageMedia(this)
                || preferences.getBoolean(PREF_QUICK_MOVE_ASKED, false)) return;
        preferences.edit().putBoolean(PREF_QUICK_MOVE_ASKED, true).apply();
        new AlertDialog.Builder(this)
                .setTitle("확인창 없이 바로 이동할까요?")
                .setMessage("Android 설정에서 '미디어 관리'를 허용하면 이동할 때마다 나오는 시스템 확인창이 사라집니다. 언제든 설정에서 끌 수 있습니다.")
                .setPositiveButton("설정 열기", (dialog, which) -> openQuickMoveSettings())
                .setNegativeButton("나중에", null)
                .show();
    }

    private void openQuickMoveSettings() {
        try {
            startActivity(new Intent(Settings.ACTION_REQUEST_MANAGE_MEDIA, Uri.parse("package:" + getPackageName())));
        } catch (ActivityNotFoundException error) {
            toast("이 기기에서는 설정 화면을 열 수 없습니다.");
        }
    }

    // ---- Library ----

    private void reload() {
        io.execute(() -> {
            List<Album> found = repository.scan();
            List<String> recent = store.recentDestinations();
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                albums.clear();
                albums.addAll(found);
                recentPaths = recent;
                if (folderPath != null && album(folderPath) == null) folderPath = null;
                showItems();
                if (!analysing) prepareInBackground();
            });
        });
    }

    private void showItems() {
        List<MediaItem> items = new ArrayList<>();
        for (Album album : albums) {
            if (folderPath == null || folderPath.equals(album.relativePath)) items.addAll(album.items);
        }
        items.sort(AlbumRepository.NEWEST_FIRST);
        grid.setItems(items);
    }

    private void openFolder(String path) {
        folderPath = path;
        grid.clearSelection();
        showItems();
        grid.setSelection(0);
    }

    private Album album(String path) {
        for (Album album : albums) if (album.relativePath.equals(path)) return album;
        return null;
    }

    private void prepareInBackground() {
        int run = analysisRun.incrementAndGet();
        List<Album> targets = sortingTargets();
        analysis.execute(() -> engine.prepare(targets, () -> analysisRun.get() != run));
    }

    // ---- Moving ----

    /** Folders used for past moves first, then the ones with the newest pictures. */
    private List<Album> destinations(List<MediaItem> items) {
        boolean onlyVideos = true;
        for (MediaItem item : items) onlyVideos &= item.video;
        Set<Album> ordered = new LinkedHashSet<>();
        for (String path : recentPaths) {
            Album album = album(path);
            if (album != null) ordered.add(album);
        }
        for (Album album : albums) if (!AlbumRepository.looksLikeInbox(album.relativePath)) ordered.add(album);
        ordered.addAll(albums);
        List<Album> result = new ArrayList<>();
        for (Album album : ordered) {
            if (AlbumRepository.canReceive(album.relativePath, onlyVideos)) result.add(album);
        }
        return result;
    }

    /** The folder all of these files are in, or null when they come from several. */
    private static String currentFolder(List<MediaItem> items) {
        String path = null;
        for (MediaItem item : items) {
            if (path != null && !path.equals(item.relativePath)) return null;
            path = item.relativePath;
        }
        return path;
    }

    private void moveTo(List<MediaItem> items, String path) {
        List<MediaMover.Plan> plans = new ArrayList<>();
        for (MediaItem item : items) {
            if (!item.relativePath.equals(path)) plans.add(new MediaMover.Plan(item.uri, item.relativePath, path));
        }
        startMove(plans);
    }

    private void startMove(List<MediaMover.Plan> plans) {
        if (mover.isBusy()) return;
        if (plans.isEmpty()) {
            toast("이미 그 폴더에 있습니다.");
        } else if (plans.size() > MediaMover.MAX_ITEMS) {
            toast("Android 제한으로 한 번에 2,000개까지 이동할 수 있습니다.");
        } else {
            lastDestination = plans.get(0).to;
            for (MediaMover.Plan plan : plans) if (!plan.to.equals(lastDestination)) lastDestination = null;
            mover.move(plans);
        }
    }

    private String lastDestination;

    @Override public void onMoveFinished(int moved, int total, boolean undo) {
        if (isDestroyed()) return;
        String failed = moved < total ? " · " + (total - moved) + "개 실패" : "";
        if (undo) {
            showSnackbar(moved + "개를 원래 폴더로 되돌렸습니다" + failed, false);
        } else {
            String where = lastDestination == null ? "폴더별로 " : MediaItem.displayNameForPath(lastDestination) + " 폴더로 ";
            showSnackbar(where + moved + "개 이동" + failed, moved > 0);
            if (moved > 0) offerQuickMove();
        }
        review = null;
        grid.clearSelection();
        reload();
    }

    @Override public void onMoveCancelled() {
        refresh();
        toast("이동하지 않았습니다.");
    }

    private void undoLatest() {
        if (mover.isBusy()) return;
        List<FeatureStore.MoveRecord> records = store.latestUndoBatch();
        if (records.isEmpty()) toast("되돌릴 이동이 없습니다.");
        else mover.undo(records);
    }

    private void askNewFolder(Consumer<String> onPath) {
        EditText input = new EditText(this);
        input.setHint("폴더 이름");
        input.setSingleLine(true);
        FrameLayout frame = new FrameLayout(this);
        frame.setPadding(dp(20), dp(8), dp(20), 0);
        frame.addView(input);
        new AlertDialog.Builder(this).setTitle("새 폴더").setView(frame)
                .setPositiveButton("만들기", (dialog, which) -> {
                    String name = input.getText().toString().replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", " ")
                            .replaceAll("^[. ]+|[. ]+$", "");
                    if (name.isEmpty()) toast("폴더 이름을 입력하세요.");
                    else onPath.accept("Pictures/" + name + "/");
                })
                .setNegativeButton("취소", null).show();
        input.requestFocus();
    }

    // ---- Automatic sorting ----

    private boolean usedForSorting(Album album) {
        if (preferences.getStringSet(PREF_EXCLUDED, Set.of()).contains(album.relativePath)) return false;
        return preferences.getStringSet(PREF_INCLUDED, Set.of()).contains(album.relativePath)
                || !AlbumRepository.looksLikeInbox(album.relativePath);
    }

    /** Folders the user switched on against the app's own judgement. */
    private Set<String> pinnedFolders() {
        return new HashSet<>(preferences.getStringSet(PREF_INCLUDED, Set.of()));
    }

    private static boolean canBeSortingTarget(Album album) {
        return album.items.size() >= ClassifierEngine.MIN_EXAMPLES
                && AlbumRepository.canReceive(album.relativePath, false);
    }

    private List<Album> sortingTargets() {
        List<Album> result = new ArrayList<>();
        for (Album album : albums) if (canBeSortingTarget(album) && usedForSorting(album)) result.add(album);
        return result;
    }

    private void chooseSortingFolders() {
        List<Album> choices = new ArrayList<>();
        for (Album album : albums) if (canBeSortingTarget(album)) choices.add(album);
        String[] names = new String[choices.size()];
        boolean[] checked = new boolean[choices.size()];
        for (int i = 0; i < names.length; i++) {
            names[i] = choices.get(i).name + " (" + choices.get(i).items.size() + ")";
            checked[i] = usedForSorting(choices.get(i));
        }
        new AlertDialog.Builder(this).setTitle("자동 분류에 쓸 폴더")
                .setMultiChoiceItems(names, checked, (dialog, which, value) -> checked[which] = value)
                .setPositiveButton("적용", (dialog, which) -> {
                    Set<String> included = new HashSet<>();
                    Set<String> excluded = new HashSet<>();
                    for (int i = 0; i < checked.length; i++) {
                        String path = choices.get(i).relativePath;
                        if (!checked[i]) excluded.add(path);
                        else if (AlbumRepository.looksLikeInbox(path) || pinnedFolders().contains(path)) included.add(path);
                    }
                    preferences.edit().putStringSet(PREF_INCLUDED, included)
                            .putStringSet(PREF_EXCLUDED, excluded).apply();
                    prepareInBackground();
                })
                .setNegativeButton("취소", null).show();
    }

    private void sortAutomatically() {
        List<MediaItem> items = grid.selectedItems();
        List<Album> targets = sortingTargets();
        Set<String> pinned = pinnedFolders();
        if (targets.isEmpty()) {
            toast("사진이 3장 이상 든 폴더가 있어야 자동으로 분류할 수 있습니다.");
            return;
        }
        analyse("비슷한 폴더를 찾는 중…",
                (cancelled, progress) -> engine.analyze(targets, pinned, items, cancelled, progress), this::openReview);
    }

    private interface Task<T> {
        T run(BooleanSupplier cancelled, ClassifierEngine.Progress progress);
    }

    /** Runs a cancellable analysis with the progress panel; onDone is skipped when cancelled. */
    private <T> void analyse(String label, Task<T> task, Consumer<T> onDone) {
        int run = analysisRun.incrementAndGet();
        analysing = true;
        progressBar.setProgress(0);
        progressText.setText(label);
        refresh();
        analysis.execute(() -> {
            T result;
            try {
                result = task.run(() -> analysisRun.get() != run, (done, total) -> runOnUiThread(() -> {
                    if (analysisRun.get() != run) return;
                    progressBar.setMax(total);
                    progressBar.setProgress(done);
                    progressText.setText(label + "  " + done + "/" + total);
                }));
            } catch (RuntimeException error) {
                android.util.Log.e("GalleryMata", "Analysis failed", error);
                runOnUiThread(() -> {
                    if (analysisRun.get() != run) return;
                    cancelAnalysis();
                    toast("분석하지 못했습니다. 다시 시도해 주세요.");
                });
                return;
            }
            runOnUiThread(() -> {
                if (result == null || analysisRun.get() != run) return;
                analysing = false;
                refresh();
                onDone.accept(result);
            });
        });
    }

    /** Read-only: shows how well sorting reproduces the folders the user already made. */
    private void measureAccuracy() {
        List<Album> targets = sortingTargets();
        Set<String> pinned = pinnedFolders();
        analyse("정확도를 재는 중…", (cancelled, progress) -> engine.measure(targets, pinned, cancelled, progress),
                report -> new AlertDialog.Builder(this).setTitle("분류 정확도").setMessage(report)
                        .setPositiveButton("닫기", null)
                        .setNeutralButton("복사", (dialog, which) -> getSystemService(ClipboardManager.class)
                                .setPrimaryClip(ClipData.newPlainText("분류 정확도", report)))
                        .show());
    }

    private void cancelAnalysis() {
        analysisRun.incrementAndGet();
        analysing = false;
        refresh();
    }

    private void openReview(List<ClassifierEngine.Suggestion> suggestions) {
        review = new ReviewAdapter(this, thumbnails, suggestions, new ReviewAdapter.Listener() {
            @Override public void onChanged() { if (review != null) refresh(); }
            @Override public void onRetarget(List<ClassifierEngine.Suggestion> chosen) { retarget(chosen); }
            @Override public void onUnsure(ClassifierEngine.Suggestion suggestion) {
                List<ClassifierEngine.Suggestion> queue = review.unsure();
                decide(queue, queue.indexOf(suggestion));
            }
        });
        reviewList.setAdapter(review);
        refresh();
    }

    private void retarget(List<ClassifierEngine.Suggestion> chosen) {
        List<MediaItem> items = new ArrayList<>();
        for (ClassifierEngine.Suggestion suggestion : chosen) items.add(suggestion.item);
        retarget(chosen, items, () -> { });
    }

    private void assign(List<ClassifierEngine.Suggestion> chosen, Album album) {
        for (ClassifierEngine.Suggestion suggestion : chosen) {
            suggestion.target = album;
            suggestion.level = AlbumClassifier.Level.HIGH;
            suggestion.selected = true;
        }
        if (review != null) review.rebuild();
    }

    /** Shows one undecided picture with its likeliest folders, then moves on to the next. */
    private void decide(List<ClassifierEngine.Suggestion> queue, int index) {
        if (review == null || index < 0 || index >= queue.size()) return;
        ClassifierEngine.Suggestion suggestion = queue.get(index);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(16), dp(12), dp(16), 0);
        ImageView picture = new ImageView(this);
        picture.setContentDescription(suggestion.item.name);
        thumbnails.largeInto(picture, suggestion.item);
        content.addView(picture, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                Math.min(dp(320), getResources().getDisplayMetrics().heightPixels * 2 / 5)));
        LinearLayout choices = new LinearLayout(this);
        choices.setGravity(Gravity.CENTER);
        choices.setPadding(0, dp(14), 0, 0);
        content.addView(choices);

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("어디로 옮길까요?  " + (index + 1) + "/" + queue.size())
                .setView(content)
                .setPositiveButton("건너뛰기", (d, which) -> decide(queue, index + 1))
                .setNegativeButton("그만", null)
                .setNeutralButton("다른 폴더", (d, which) ->
                        retarget(List.of(suggestion), List.of(suggestion.item), () -> decide(queue, index + 1)))
                .create();
        for (Album album : suggestion.candidates) {
            ImageView cover = new ImageView(this);
            cover.setScaleType(ImageView.ScaleType.CENTER_CROP);
            if (!album.items.isEmpty()) thumbnails.into(cover, album.items.get(0));
            addFolderCard(choices, cover, album.name, v -> {
                dialog.dismiss();
                assign(List.of(suggestion), album);
                decide(queue, index + 1);
            });
        }
        dialog.show();
    }

    private void retarget(List<ClassifierEngine.Suggestion> chosen, List<MediaItem> items, Runnable then) {
        Consumer<Album> apply = album -> {
            assign(chosen, album);
            then.run();
        };
        FolderPicker.show(this, chosen.size() + "개를 옮길 폴더", destinations(items), currentFolder(items), thumbnails,
                () -> askNewFolder(path -> apply.accept(new Album(path, null))), apply);
    }

    private void closeReview() {
        review = null;
        reviewList.setAdapter(null);
        refresh();
    }

    private void moveReviewed() {
        List<MediaMover.Plan> plans = new ArrayList<>();
        for (ClassifierEngine.Suggestion suggestion : review.selected()) {
            if (!suggestion.item.relativePath.equals(suggestion.target.relativePath)) {
                plans.add(new MediaMover.Plan(suggestion.item.uri, suggestion.item.relativePath,
                        suggestion.target.relativePath));
            }
        }
        startMove(plans);
    }

    // ---- Views ----

    @Override public void onSelectionChanged() {
        if (movePanel != null) refresh();
    }

    @Override public void onOpen(MediaItem item) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW).setDataAndType(item.uri, item.mimeType)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
        } catch (ActivityNotFoundException error) {
            toast("이 파일을 열 수 있는 앱이 없습니다.");
        }
    }

    private void refresh() {
        int selected = grid.selectedCount();
        boolean reviewing = review != null;
        boolean selecting = selected > 0 && !reviewing;

        Album folder = folderPath == null ? null : album(folderPath);
        title.setText(reviewing ? "자동 분류 결과" : selecting ? selectionTitle(selected)
                : (folder == null ? "전체 사진" : folder.name) + " ▾");
        title.setClickable(!reviewing && !selecting);
        leftAction.setVisibility(reviewing || selecting ? View.VISIBLE : View.GONE);
        rightAction.setText(selecting ? "전체" : "⋮");
        rightAction.setContentDescription(selecting ? "전체 선택" : "메뉴");
        rightAction.setVisibility(reviewing || analysing ? View.INVISIBLE : View.VISIBLE);

        grid.setVisibility(reviewing ? View.GONE : View.VISIBLE);
        grid.setEnabled(!analysing);
        reviewList.setVisibility(reviewing ? View.VISIBLE : View.GONE);
        boolean noAccess = !hasMediaAccess();
        boolean partial = hasPartialAccess();
        accessBar.setVisibility(partial && grid.getCount() > 0 && !reviewing ? View.VISIBLE : View.GONE);
        message.setVisibility(!reviewing && (noAccess || grid.getCount() == 0) ? View.VISIBLE : View.GONE);
        message.setText(noAccess || partial
                ? "폴더를 모두 보려면 다음 창에서\n'모두 허용'을 골라 주세요.\n\n'제한된 액세스'나 '사진 선택'을 고르면\n직접 고른 사진만 보입니다.\n사진은 기기 밖으로 나가지 않습니다.\n\n▶ 눌러서 허용하기"
                : "사진이 없습니다.");

        boolean wasOpen = movePanel.getVisibility() == View.VISIBLE;
        movePanel.setVisibility(selecting && !analysing ? View.VISIBLE : View.GONE);
        if (selecting && !analysing) {
            snackbar.setVisibility(View.GONE);
            fillFolderStrip(!wasOpen);
        }
        progressPanel.setVisibility(analysing ? View.VISIBLE : View.GONE);
        reviewMove.setVisibility(reviewing ? View.VISIBLE : View.GONE);
        if (reviewing) {
            int count = review.selected().size();
            reviewMove.setText(count == 0 ? "옮길 사진을 선택하세요" : count + "개 이동");
            reviewMove.setEnabled(count > 0);
            reviewMove.setAlpha(count > 0 ? 1f : 0.5f);
        }
    }

    private String selectionTitle(int count) {
        Album current = album(currentFolder(grid.selectedItems()));
        return count + "개 선택" + (current == null ? "" : " · " + current.name);
    }

    private String stripKey = "";

    private void fillFolderStrip(boolean scrollToStart) {
        List<Album> all = destinations(grid.selectedItems());
        List<Album> shown = all.subList(0, Math.min(RECENT_FOLDERS, all.size()));
        String current = currentFolder(grid.selectedItems());
        StringBuilder key = new StringBuilder(current == null ? "" : current).append('\n');
        for (Album album : shown) key.append(album.relativePath).append(album.items.get(0).uri).append('\n');
        if (scrollToStart) ((HorizontalScrollView) folderStrip.getParent()).scrollTo(0, 0);
        if (key.toString().equals(stripKey) && folderStrip.getChildCount() > 0) return;
        stripKey = key.toString();
        folderStrip.removeAllViews();
        for (Album album : shown) {
            ImageView cover = new ImageView(this);
            cover.setScaleType(ImageView.ScaleType.CENTER_CROP);
            thumbnails.into(cover, album.items.get(0));
            // Shown rather than hidden: a folder that silently disappears looks like a bug.
            if (album.relativePath.equals(current)) {
                addFolderCard(folderStrip, currentCover(cover), album.name,
                        v -> toast("선택한 사진은 이미 '" + album.name + "' 폴더에 있습니다."))
                        .setContentDescription(album.name + ", 현재 폴더");
            } else {
                addFolderCard(folderStrip, cover, album.name,
                        v -> moveTo(grid.selectedItems(), album.relativePath));
            }
        }
        TextView plus = new TextView(this);
        plus.setText("+");
        plus.setTextSize(30);
        plus.setGravity(Gravity.CENTER);
        plus.setTextColor(getColor(R.color.primary));
        addFolderCard(folderStrip, plus, "새 폴더", v -> askNewFolder(path -> moveTo(grid.selectedItems(), path)));
    }

    private View currentCover(ImageView cover) {
        FrameLayout frame = new FrameLayout(this);
        frame.addView(cover, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        TextView note = new TextView(this);
        note.setText("현재 폴더");
        note.setTextSize(13);
        note.setTextColor(0xFFFFFFFF);
        note.setGravity(Gravity.CENTER);
        note.setBackgroundColor(0x99000000);
        frame.addView(note, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        return frame;
    }

    private LinearLayout addFolderCard(LinearLayout parent, View cover, String name, View.OnClickListener onClick) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(5), 0, dp(5), 0);
        cover.setBackground(rounded(R.color.placeholder, 14));
        cover.setClipToOutline(true);
        card.addView(cover, new LinearLayout.LayoutParams(dp(76), dp(76)));
        TextView label = text(13, R.color.text_primary);
        label.setText(name);
        label.setGravity(Gravity.CENTER);
        label.setSingleLine(true);
        label.setEllipsize(TextUtils.TruncateAt.END);
        label.setPadding(0, dp(4), 0, 0);
        card.addView(label, new LinearLayout.LayoutParams(dp(76), ViewGroup.LayoutParams.WRAP_CONTENT));
        card.setContentDescription(name + " 폴더로 이동");
        card.setOnClickListener(onClick);
        parent.addView(card);
        return card;
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(getColor(R.color.background));
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            } else {
                view.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                        insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            }
            return insets;
        });

        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(8), dp(4), dp(8), dp(4));
        leftAction = text(20, R.color.text_primary);
        leftAction.setText("✕");
        leftAction.setContentDescription("닫기");
        leftAction.setGravity(Gravity.CENTER);
        leftAction.setOnClickListener(v -> onBackPressed());
        header.addView(leftAction, new LinearLayout.LayoutParams(dp(48), dp(48)));
        title = text(22, R.color.text_primary);
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        title.setPadding(dp(10), dp(8), dp(10), dp(8));
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        title.setOnClickListener(v -> {
            List<Album> choices = new ArrayList<>();
            choices.add(null);
            choices.addAll(albums);
            FolderPicker.show(this, "폴더", choices, null, thumbnails, null,
                    album -> openFolder(album == null ? null : album.relativePath));
        });
        header.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        rightAction = text(18, R.color.primary);
        rightAction.setGravity(Gravity.CENTER);
        rightAction.setOnClickListener(v -> {
            if (grid.selectedCount() > 0) grid.toggleAll();
            else showMenu();
        });
        header.addView(rightAction, new LinearLayout.LayoutParams(dp(56), dp(48)));
        root.addView(header);

        accessBar = text(14, R.color.primary);
        accessBar.setText("일부 사진만 보입니다 · 눌러서 '모두 허용'으로 바꾸기");
        accessBar.setPadding(dp(18), dp(10), dp(18), dp(14));
        accessBar.setOnClickListener(v -> askAccessAgain());
        root.addView(accessBar);

        body = new FrameLayout(this);
        grid = new PhotoGrid(this, thumbnails, preferences.getInt(PREF_COLUMNS, PhotoGrid.DEFAULT_COLUMNS), this);
        body.addView(grid);
        reviewList = new ListView(this);
        reviewList.setDivider(null);
        body.addView(reviewList);
        message = text(16, R.color.text_secondary);
        message.setGravity(Gravity.CENTER);
        message.setPadding(dp(32), dp(32), dp(32), dp(32));
        message.setOnClickListener(v -> { if (!hasMediaAccess() || hasPartialAccess()) askAccessAgain(); });
        body.addView(message);
        root.addView(body, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        buildMovePanel(root);
        buildProgressPanel(root);
        reviewMove = primaryButton(v -> moveReviewed());
        root.addView(reviewMove, buttonParams());
        buildSnackbar(root);
        setContentView(root);
        refresh();
    }

    @Override public void onColumnsChanged(int columns) {
        preferences.edit().putInt(PREF_COLUMNS, columns).apply();
    }

    private void buildMovePanel(LinearLayout root) {
        movePanel = new LinearLayout(this);
        movePanel.setOrientation(LinearLayout.VERTICAL);
        movePanel.setBackgroundColor(getColor(R.color.surface));
        movePanel.setElevation(dp(8));
        LinearLayout heading = new LinearLayout(this);
        heading.setGravity(Gravity.CENTER_VERTICAL);
        heading.setPadding(dp(16), dp(4), dp(4), 0);
        TextView label = text(14, R.color.text_secondary);
        label.setText("최근 폴더로 이동");
        heading.addView(label, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        TextView all = text(14, R.color.primary);
        all.setText("모든 폴더");
        all.setGravity(Gravity.CENTER);
        all.setPadding(dp(12), 0, dp(12), 0);
        all.setOnClickListener(v -> {
            List<MediaItem> items = grid.selectedItems();
            FolderPicker.show(this, items.size() + "개를 옮길 폴더", destinations(items), currentFolder(items), thumbnails,
                    () -> askNewFolder(path -> moveTo(items, path)), album -> moveTo(items, album.relativePath));
        });
        heading.addView(all, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(44)));
        movePanel.addView(heading);
        HorizontalScrollView scroll = new HorizontalScrollView(this);
        scroll.setHorizontalScrollBarEnabled(false);
        scroll.setClipToPadding(false);
        scroll.setPadding(dp(11), 0, dp(11), 0);
        folderStrip = new LinearLayout(this);
        scroll.addView(folderStrip);
        movePanel.addView(scroll);
        TextView auto = primaryButton(v -> sortAutomatically());
        auto.setText("비슷한 폴더로 자동 분류");
        movePanel.addView(auto, buttonParams());
        root.addView(movePanel);
    }

    private void buildProgressPanel(LinearLayout root) {
        progressPanel = new LinearLayout(this);
        progressPanel.setKeepScreenOn(true); // Applies only while the panel is visible.
        progressPanel.setOrientation(LinearLayout.VERTICAL);
        progressPanel.setPadding(dp(16), dp(12), dp(16), dp(8));
        progressPanel.setBackgroundColor(getColor(R.color.surface));
        progressText = text(14, R.color.text_primary);
        progressPanel.addView(progressText);
        progressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progressPanel.addView(progressBar);
        TextView cancel = text(15, R.color.primary);
        cancel.setText("취소");
        cancel.setGravity(Gravity.CENTER);
        cancel.setOnClickListener(v -> cancelAnalysis());
        progressPanel.addView(cancel, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44)));
        root.addView(progressPanel);
    }

    private void buildSnackbar(LinearLayout root) {
        snackbar = new LinearLayout(this);
        snackbar.setGravity(Gravity.CENTER_VERTICAL);
        snackbar.setPadding(dp(16), 0, dp(4), 0);
        snackbar.setBackground(rounded(R.color.text_primary, 12));
        snackbarText = text(14, R.color.surface);
        snackbar.addView(snackbarText, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        TextView undo = text(14, R.color.accent);
        undo.setText("실행취소");
        undo.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        undo.setGravity(Gravity.CENTER);
        undo.setPadding(dp(14), 0, dp(14), 0);
        undo.setOnClickListener(v -> undoLatest());
        snackbar.addView(undo, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)));
        snackbar.setVisibility(View.GONE);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.setMargins(dp(12), dp(8), dp(12), dp(8));
        root.addView(snackbar, params);
    }

    private void showSnackbar(String text, boolean canUndo) {
        snackbarText.setText(text);
        snackbar.getChildAt(1).setVisibility(canUndo ? View.VISIBLE : View.GONE);
        snackbar.setMinimumHeight(dp(48));
        snackbar.setVisibility(View.VISIBLE);
        snackbar.removeCallbacks(hideSnackbar);
        snackbar.postDelayed(hideSnackbar, 8000);
    }

    private void showMenu() {
        Map<String, Runnable> actions = new LinkedHashMap<>();
        actions.put("최근 이동 되돌리기", this::undoLatest);
        actions.put("자동 분류에 쓸 폴더", this::chooseSortingFolders);
        actions.put("분류 정확도 확인", this::measureAccuracy);
        if (Build.VERSION.SDK_INT >= 31) actions.put("이동 확인창 설정", this::openQuickMoveSettings);
        String[] names = actions.keySet().toArray(new String[0]);
        new AlertDialog.Builder(this)
                .setItems(names, (dialog, which) -> actions.get(names[which]).run()).show();
    }

    /** The system prompt can stop appearing, so a second attempt goes to the settings page. */
    private void askAccessAgain() {
        if (!askedThisSession) {
            askedThisSession = true;
            requestMediaAccess();
            return;
        }
        toast("권한 → 사진 및 동영상 → 항상 모두 허용");
        startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:" + getPackageName())));
    }

    private TextView text(int size, int color) {
        TextView view = new TextView(this);
        view.setTextSize(size);
        view.setTextColor(getColor(color));
        return view;
    }

    private TextView primaryButton(View.OnClickListener onClick) {
        TextView button = text(16, R.color.surface);
        button.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        button.setGravity(Gravity.CENTER);
        button.setBackground(rounded(R.color.primary, 14));
        button.setOnClickListener(onClick);
        return button;
    }

    private LinearLayout.LayoutParams buttonParams() {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(50));
        params.setMargins(dp(16), dp(12), dp(16), dp(10));
        return params;
    }

    private GradientDrawable rounded(int color, int radius) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(getColor(color));
        shape.setCornerRadius(dp(radius));
        return shape;
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        mover.onActivityResult(request, result);
    }

    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }

    private void toast(String text) { Toast.makeText(this, text, Toast.LENGTH_SHORT).show(); }
}

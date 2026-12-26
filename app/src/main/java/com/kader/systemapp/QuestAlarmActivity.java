package com.kader.systemapp;

import android.app.Activity;
import android.app.NotificationManager;
import android.content.Context;
import android.content.Intent;
import android.content.res.AssetFileDescriptor;
import android.graphics.Color;
import android.media.AudioAttributes;
import android.media.SoundPool;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import org.json.JSONObject;

/**
 * v5.7.13: the full-screen System quest window is now the Gemini
 * notification board itself (boss, 2026-11-11 — "make the notification
 * board when an alarm notification arrives, exactly as in the zip file,
 * nothing else touched").
 *
 * The window is a WebView hosting app/src/main/assets/alarm-board-v21.html:
 * the kader-notif-overlay copied from the Gemini file (index_9) — the
 * horizontal Solo Leveling board frame (board-frame.jpg), "!"
 * + NOTIFICATION horizontal at the top, "PLAYER: KADER NEGASH"
 * vertical down the right edge, the triggered quest's habit typewritten
 * inside the board with the typing tick, ACCEPT / DECLINE below the
 * board, and a REPLAY ANIMATION + SOUND: ON row. All board sounds
 * (open/accept/click/whoosh/close MP3 clips + the typing tick) are the
 * board's own sounds, bundled offline — they are SEPARATE from the
 * alarm: the WAKEY loop and the System ding (QuestReceiver) play
 * unchanged and are never touched here.
 *
 * ACCEPT/DECLINE are final for the day, exactly as in v5.7.12: the tap
 * stops the alarm loop and opens MainActivity, which applies the
 * decision in the web app (quest_decision extra -> window.decideQuest;
 * the web app guards one-tap-only, so a repeated call is a no-op).
 * 100% English, zero Amharic — the app rule. Back closes the window
 * only — the alarm keeps ringing until stopped.
 *
 * v5.7.14: message mode — MainActivity now opens this same board for
 * the "Notifications allowed" confirmation (and the test notification)
 * instead of posting a small system banner: the board typewrites the
 * message itself, and ACCEPT/DECLINE only dismiss it.
 *
 * v5.7.15 (boss, 2026-11-11 — "the board was in the middle, no sound,
 * no replay animation, no anime writing, not like Gemini"):
 * - The board now sits at the TOP of the screen and slides down from
 *   above, full-width and BIG (alarm-board.html) — never in the middle.
 * - SOUND: the board's sounds were silent in v5.7.13/14 because the
 *   board script never declared `audioEnabled`, so every sound call
 *   threw ReferenceError — which also killed the typewriter (it ran
 *   after the sound call) and killed ACCEPT/DECLINE (the decide call
 *   came after the sound call). Fixed in the board script AND made
 *   reliable here: the 5 board MP3 clips + the typing tick now play
 *   NATIVELY through SoundPool (same reliable path as the WAKEY loop
 *   and the System ding), with the WebView audio only as fallback.
 * - The REPLAY ANIMATION / SOUND: ON pills below the board are deleted;
 *   tapping the board itself replays the animation, sound is always on.
 * - The old 900ms JS auto-open fallback is deleted: it raced
 *   onPageFinished and showed the WRONG habit (Fajr) at noon. A Java
 *   1500ms safety re-call of showBoard() with the REAL quest replaces it.
 *
 * v5.7.16 (boss, 2026-11-11 — board back to the MIDDLE): the overlay
 * is justify-content:center again (like the Gemini zip file), the
 * sounds were re-cut CLEAN from the SoloLevelX MP3 chime segments,
 * and scheduleAll now arms new alarms FIRST (so an update can never
 * leave alarms cancelled — Zuhr 12:35 was lost minutes after the
 * v5.7.15 install).
 *
 * v5.7.17 (boss, 2026-11-11 — he INSTALLED v5.7.16 but the board
 * was STILL at the top): the remote v5.7.16 board was verified correct
 * (justify-content:center), so the cause was the WebView serving a
 * CACHED copy of the v5.7.15 board — file:///android_asset/ pages are
 * cached in the app's cache dir, which SURVIVES app updates. Fix: the
 * WebView now clears its cache and never loads from it, and the board
 * loads with a version query, so every version has its own cache key.
 * Board look/position/sounds are UNCHANGED (middle, full-width, clean
 * sounds) — this build is the cache fix only.
 *
 * v5.7.18 (boss, 2026-11-11 — he INSTALLED v5.7.17, "just now" APK,
 * and the board was STILL at the top): the ?v=5.7.17 query did NOT
 * bust the cache — a query on a file:// URL does not create a fresh
 * cache key, and clearCache(true) is async, so the stale board kept
 * serving. Fix: the board asset is RENAMED (alarm-board-v18.html) —
 * a new filename cannot be served from any cache. A tiny "v5.7.18"
 * marker sits in the board's bottom-right corner so the boss can see
 * WHICH version is rendering. Also fixed: message/test boards kept
 * showing the Fajr habit on replay / ACCEPT / DECLINE — showAlarmBoard
 * set currentKaderHabitIdx = 0 for title-only boards; replay and
 * decide now use the habit object actually on the board.
 *
 * v5.7.19 (boss, 2026-11-11 — he INSTALLED v5.7.18, "just now" APK,
 * and the board was STILL at the top, but the "v5.7.18" marker showed
 * bottom-right, so the new file IS loading — the cache is beaten):
 * the flex centering does NOT take effect on his phone even though
 * the CSS is correct. Fix: the frame is wrapped in a
 * .kader-board-wrap div pinned to the middle by ABSOLUTE positioning
 * (top:50% + left:50% + translate(-50%,-50%)); the overlay also gets
 * height:100% alongside 100vh so it is full-height without relying
 * on the vh unit. The board asset is RENAMED again
 * (alarm-board-v19.html) — the per-version filename that beat the
 * cache. Marker updated to "v5.7.19".
 *
 * v5.7.20 (boss, 2026-11-11) — the v5.7.19 middle fix is CONFIRMED
 * WORKING: his video shows the board IN THE MIDDLE with the v5.7.19
 * marker. The remaining mistake: when a REAL quest alarm fires (Asr
 * 15:35) the board does NOT pop up — only the small notification pill
 * shows at the top, because a full-screen-intent notification only
 * takes over the screen when the device is LOCKED; unlocked, it is
 * just a heads-up pill. Fix (in QuestReceiver, not here): the alarm
 * now launches this activity DIRECTLY via startActivity, with the
 * notification kept as fallback. The board asset is RENAMED again
 * (alarm-board-v20.html) — the per-version filename that beat the
 * cache. Marker updated to "v5.7.20". Board look/position/sounds
 * are UNCHANGED (middle, full-width, clean sounds).
 *
 * v5.7.21 (boss, 2026-11-11) — he INSTALLED v5.7.20 and tested it
 * (Alarm Test): NO CHANGE — "there's no change at all". The direct
 * launch is BLOCKED on his phone: the setAlarmClock exemption did
 * NOT let the startActivity through (Android/HiOS background-
 * activity-launch rules; the try/catch in QuestReceiver swallows
 * the block, so only the notification pill shows). Fix (in
 * MainActivity, not here): the app now asks once for
 * SYSTEM_ALERT_WINDOW ("Display over other apps") — a background-
 * launch exemption — and then the direct launch works. The board
 * asset is RENAMED again (alarm-board-v21.html). Marker "v5.7.21".
 *
 * v5.7.22 (boss, 2026-11-11) — the overlay permission WORKED and the
 * board pops up. New request: a SECOND, SEPARATE notification for
 * the 4 Saitama goals, built the way Gemini made it in
 * index_0_5zor.html — the Quest Info / Goal board (63202.png) with
 * the 4 tappable rows (Push-ups / Sit-ups / Squats / Running).
 * His corrections, kept exactly: it is a NOTIFICATION, not a board;
 * Gemini's design has NO accept / decline and NOTHING extra is
 * added; it is for the notification (alarm popup), NOT for the app
 * board — §3 Quest Info & Goals is untouched, and the OTHER
 * notification board (the task board, alarm-board-v21.html) stays
 * exactly as before. So: a goal alarm (workout 05:30, run 06:00)
 * opens alarm-goal-board-v23.html; every other quest opens the task
 * board as before. The goal board's rows wire to the app's own
 * toggleGoal(kind) (±2 XP) and the goal quests are decided through
 * the existing quest-decision path (+10 XP, +10 Gold, +2 HP) — both
 * applied by MainActivity, which stays the single writer of the app
 * state. The goal board only READS the shared localStorage to seed
 * its rows; every tap is recorded in SharedPreferences (pending
 * toggles / decisions) so nothing is lost if the board is closed
 * with Back or the process dies.
 */
public class QuestAlarmActivity extends Activity {

    private static final int BG = 0xFF000000;

    private String questId = "quest";
    private String questTitle = "Quest time is here";
    // v5.7.12 passed the quest's HH:MM; the Gemini board has no time
    // line, so it is read and kept for the intent contract but not shown.
    private String questTime = "";
    private boolean saitama = false;

    private WebView webView;
    private boolean boardShown = false;
    // v5.7.15: native board sounds (SoundPool) — the 5 Gemini board MP3
    // clips bundled in assets/board-*.mp3, plus the typing tick (the
    // short click clip). SoundPool is the reliable path: WebView audio
    // was silent for two versions. USAGE_ALARM so the sounds play
    // over the alarm loop and through Do Not Disturb, like the ding.
    private SoundPool boardSounds;
    private final java.util.Map<String, Integer> boardSoundIds = new java.util.HashMap<>();
    private final java.util.Map<String, Boolean> boardSoundLoaded = new java.util.HashMap<>();
    private final Handler boardSoundHandler = new Handler(Looper.getMainLooper());
    // v5.7.14: message mode — the board is a plain notification message
    // (e.g. the "Notifications allowed" confirmation), not a quest alarm.
    // ACCEPT/DECLINE then only dismiss the board (and stop any alarm loop
    // that happens to be running) — no quest decision is applied and
    // MainActivity is not re-launched, because the user is already in it.
    private boolean messageMode = false;
    // v5.7.22: goal mode — a Saitama alarm opens the SEPARATE goal
    // notification (alarm-goal-board-v22.html, Gemini's Quest Info /
    // Goal board) instead of the task board. Every other quest keeps
    // the task board exactly as before.
    private boolean goalMode = false;
    // v5.7.23: TEST mode — the "Goal Test (1 min)" button schedules a
    // "goaltest" alarm that opens the SAME goal board as a preview.
    // In test mode the board writes NOTHING (no row toggles, no quest
    // decisions, no XP/Gold/HP): the bridge drops every write, and
    // the board JS never calls the bridge at all. The test runs on a
    // non-Saitama day and must not complete his real goals.
    private boolean testMode = false;
    // v5.7.25: LEVEL-UP mode — a level-up (from MainActivity, or the
    // "Level Up Test (1 min)" alarm) opens the SEPARATE level-up board
    // (alarm-board-levelup-v25.html): the deed first, then
    // "Leveled up!". NO accept/decline, NO state writes, NO quest
    // decision — tap or Back just dismisses it.
    private boolean levelUpMode = false;
    private String levelUpDeed = "";
    // v5.7.22: SharedPreferences keys for the goal board's pending
    // state. The board records every row tap (toggleGoalRow) and
    // every completed quest (goalQuestComplete) here, as JSON
    // {"date":"yyyy-MM-dd","kinds":[...]} / {"date":...,"quests":[...]},
    // so a tap is never lost if the board is closed with Back, the
    // overlay is tapped away, or the process dies. MainActivity
    // consumes them (toggles first, then decisions) on its next
    // page load / new intent / resume, and drops them if the date
    // is not today. Same prefs file MainActivity already uses.
    private static final String GOAL_PREFS = "solo_leveling_prefs";
    private static final String GOAL_PENDING_TOGGLES = "goal_pending_toggles";
    private static final String GOAL_PENDING_DECISIONS = "goal_pending_decisions";

    // Gemini kaderHabitsList order (index_9): the triggered quest's task.
    // -1 = no habit for this quest — the board then typewrites the quest
    // title itself (see showAlarmBoard in alarm-board-v21.html).
    // v5.7.29: re-pointed to the routine (16 quests since v5.7.32).
    // Quests with no matching habit (pubg1 + the PUBG stop alarm)
    // return -1 and get the title-only board.
    private static int habitIndexForQuest(String questId) {
        if (questId == null) return -1;
        if ("subhi".equals(questId)) return 0;
        if ("workout".equals(questId)) return 1;
        if ("bandworkout".equals(questId)) return 2;
        if ("activerest".equals(questId)) return 2;
        if ("run".equals(questId)) return 3;
        // v5.7.46: breakfast deleted (restshower Sun-Fri replaces it);
        // restshower has no habit text — title-only board, as in v5.7.45.
        if ("school".equals(questId)) return 5;
        if ("zuhr".equals(questId)) return 6;
        if ("english".equals(questId)) return 7;
        if ("asr".equals(questId)) return 8;
        // v5.7.51: notes quest deleted; new quests (saitama-sun/dumbbell/englishtalk) use the title-only board (-1)
        if ("maghrib".equals(questId)) return 12;
        if ("deepstudy".equals(questId)) return 13;
        if ("isha".equals(questId)) return 14;
        if ("sleep".equals(questId)) return 16;
        return -1;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Intent intent = getIntent();
        if (intent != null) {
            if (intent.getStringExtra("quest_id") != null) {
                questId = intent.getStringExtra("quest_id");
            }
            if (intent.getStringExtra("quest_title") != null) {
                questTitle = intent.getStringExtra("quest_title");
            }
            if (intent.getStringExtra("quest_time") != null) {
                questTime = intent.getStringExtra("quest_time");
            }
            saitama = intent.getBooleanExtra("show_quest_info", false);
            messageMode = intent.getBooleanExtra("board_message", false);
            testMode = intent.getBooleanExtra("goal_test", false)
                    || intent.getBooleanExtra("levelup_test", false);
            // v5.7.25: level-up mode — the deed to show first, then
            // "Leveled up!". MainActivity passes the real deed (the
            // quest/goal that leveled him up); the test alarm passes
            // the sample deed "You done your Goal".
            levelUpMode = "levelup".equals(intent.getStringExtra("board_mode"));
            if (intent.getStringExtra("deed") != null) {
                levelUpDeed = intent.getStringExtra("deed");
            }
        }
        // v5.7.22: goal quests open the separate GOAL notification;
        // message boards and every other quest keep the task board.
        // v5.7.23: the "goaltest" alarm opens the same goal board as a
        // preview (testMode — writes nothing).
        // v5.7.25: level-up mode opens the separate LEVEL-UP board, not
        // the goal board and not the task board.
        // v5.7.29: goal quests are now Morning Workout + Outdoor Running.
        // v5.7.48: workout = Dips/Pull-Ups/Six Pack (task board);
        // only the Sunday run opens the goal board.
        goalMode = !messageMode && !levelUpMode
                && ("run".equals(questId)
                || "goaltest".equals(questId));
        // Show over the lock screen and turn the screen on, like a clock alarm.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
        }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                | WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
                | WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD);
        // Full-screen immersive: hide status + navigation bars.
        View decor = getWindow().getDecorView();
        decor.setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_FULLSCREEN);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(BG);

        webView = new WebView(this);
        webView.setBackgroundColor(BG);
        webView.setOverScrollMode(View.OVER_SCROLL_NEVER);
        webView.setVerticalScrollBarEnabled(false);
        webView.setHorizontalScrollBarEnabled(false);
        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        // v5.7.22: the goal board seeds its 4 rows by READING the
        // app's shared localStorage (soloLevelingSaveV4) — DOM storage
        // must be on for that read. Harmless for the task board (it
        // never touches localStorage).
        settings.setDomStorageEnabled(true);
        // The board plays its open MP3 + typing tick as soon as it
        // appears — no user gesture has happened yet at alarm time.
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setBuiltInZoomControls(false);
        settings.setDisplayZoomControls(false);
        // Local asset page only (no remote content): let its frame
        // image + MP3 clips load as relative file:// subresources.
        settings.setAllowFileAccess(true);
        settings.setAllowFileAccessFromFileURLs(true);
        settings.setAllowUniversalAccessFromFileURLs(true);
        // v5.7.18: CACHE FIX (v5.7.17's ?v= query did NOT bust the
        // cache — a query on a file:// URL is not a fresh cache key,
        // and clearCache(true) is async). The board asset is RENAMED
        // each version now (alarm-board-v21.html) — a new filename
        // cannot be served from any cache. clearCache + LOAD_NO_CACHE
        // stay as belt-and-braces; the board must always be the
        // CURRENT assets, never a stale copy.
        webView.clearCache(true);
        settings.setCacheMode(WebSettings.LOAD_NO_CACHE);
        webView.setWebChromeClient(new WebChromeClient());
        webView.addJavascriptInterface(new AlarmBridge(), "AndroidAlarm");
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                showBoard();
            }
        });
        root.addView(webView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
        setContentView(root);
        initBoardSounds();
        // v5.7.21: new filename = fresh cache key (see above — the
        // ?v= query on the old filename did not bust the cache).
        // v5.7.22: goal mode loads the separate goal board asset
        // (alarm-goal-board-v22.html) — a new filename, so no stale
        // task board can ever serve in its place.
        // v5.7.23: goal board RENAMED again (alarm-goal-board-v23.html)
        // — the test-mode flag is a real behavior change, and a stale
        // cached v22 (which ignores the flag) would let preview taps
        // write real state. Same rename-each-version rule as v5.7.18-22.
        // v5.7.25: level-up mode loads its own board asset
        // (alarm-board-levelup-v25.html) — a new filename, so no stale
        // task board can ever serve in its place.
        webView.loadUrl(levelUpMode
                ? "file:///android_asset/alarm-board-levelup-v25.html"
                : goalMode
                ? "file:///android_asset/alarm-goal-board-v23.html"
                : "file:///android_asset/alarm-board-v21.html");
        // v5.7.15 safety net: if onPageFinished is ever missed, re-open
        // the board with the REAL quest after 1500ms (showBoard() is a
        // no-op once the board is shown — it can never show a wrong
        // habit, unlike the old JS fallback).
        new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
            @Override public void run() { showBoard(); }
        }, 1500);
    }

    // v5.7.15: load the board's own MP3 clips into a SoundPool so the
    // board's sounds actually play (WebView audio was silent in
    // v5.7.13/14). Loading is async — playBoardSound() retries once
    // shortly if a clip is not loaded yet when the board opens.
    private void initBoardSounds() {
        try {
            AudioAttributes attrs = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build();
            boardSounds = new SoundPool.Builder()
                    .setMaxStreams(4)
                    .setAudioAttributes(attrs)
                    .build();
            // v5.7.16: the typing tick is its own clip now — a clean,
            // crisp 80ms slice of the chime attack (board-tick.mp3),
            // NOT the 0.5s low click thump (that was muddy when fired
            // ~43x during typewriting). Sound is always on, no toggle.
            final String[] clips = {"open", "accept", "click", "whoosh", "close", "tick"};
            for (String clip : clips) {
                try {
                    AssetFileDescriptor afd = getAssets().openFd("board-" + clip + ".mp3");
                    int id = boardSounds.load(afd, 1);
                    afd.close();
                    boardSoundIds.put(clip, id);
                    boardSoundLoaded.put(clip, false);
                } catch (Exception ignored) {}
            }
            boardSounds.setOnLoadCompleteListener(new SoundPool.OnLoadCompleteListener() {
                @Override public void onLoadComplete(SoundPool sp, int sampleId, int status) {
                    for (java.util.Map.Entry<String, Integer> e : boardSoundIds.entrySet()) {
                        if (e.getValue() == sampleId) boardSoundLoaded.put(e.getKey(), status == 0);
                    }
                }
            });
        } catch (Exception ignored) {}
    }

    private void playBoardSoundImpl(final String clip) {
        if (boardSounds == null || clip == null) return;
        final Integer id = boardSoundIds.get(clip);
        if (id == null) return;
        Boolean loaded = boardSoundLoaded.get(clip);
        if (loaded != null && loaded) {
            try { boardSounds.play(id, 1.0f, 1.0f, 1, 0, 1.0f); } catch (Exception ignored) {}
        } else {
            // Clip still loading (board opened fast) — retry once shortly.
            boardSoundHandler.postDelayed(new Runnable() {
                @Override public void run() {
                    Integer retryId = boardSoundIds.get(clip);
                    Boolean retryLoaded = boardSoundLoaded.get(clip);
                    if (boardSounds != null && retryId != null && retryLoaded != null && retryLoaded) {
                        try { boardSounds.play(retryId, 1.0f, 1.0f, 1, 0, 1.0f); } catch (Exception ignored) {}
                    }
                }
            }, 200);
        }
    }

    // Open the board with this alarm's habit (once — onPageFinished can
    // fire again on a reload; the 1500ms safety re-call in onCreate
    // covers a missed call, so a second call here is harmless but skipped).
    private void showBoard() {
        if (boardShown || webView == null) return;
        boardShown = true;
        // v5.7.25: level-up mode — the level-up board gets the deed
        // first, then "Leveled up!". In test mode the deed is the
        // sample ("You done your Goal"); nothing is written either way.
        if (levelUpMode) {
            final String js;
            try {
                js = "window.showLevelUpBoard(" + JSONObject.quote(levelUpDeed)
                        + ", " + (testMode ? "true" : "false") + ");";
            } catch (Exception e) {
                return;
            }
            try {
                webView.evaluateJavascript(js, null);
            } catch (Exception ignored) {}
            return;
        }
        // v5.7.22: goal mode opens the goal board with this alarm's
        // quest id (workout / run) — the board seeds its 4 rows from
        // the app state and shows itself.
        // v5.7.23: the goal test opens the board for "workout" (the
        // exercises are the triggered quest — push/sit/squat close
        // it) with testMode=true, so the preview writes no state.
        // A real goal alarm passes its own id, testMode=false.
        if (goalMode) {
            final String qid = "goaltest".equals(questId) ? "workout"
                    : (questId == null ? "workout" : questId);
            final String js;
            try {
                js = "window.showGoalBoard(" + JSONObject.quote(qid)
                        + ", " + (testMode ? "true" : "false") + ");";
            } catch (Exception e) {
                return;
            }
            try {
                webView.evaluateJavascript(js, null);
            } catch (Exception ignored) {}
            return;
        }
        final int idx = habitIndexForQuest(questId);
        final String title = questTitle == null ? "" : questTitle;
        final String js;
        try {
            js = "window.showAlarmBoard(" + idx + ", " + JSONObject.quote(title) + ");";
        } catch (Exception e) {
            return;
        }
        try {
            webView.evaluateJavascript(js, null);
        } catch (Exception ignored) {}
    }

    // v5.7.22: today's date (device local time) for the pending goal
    // state — MainActivity drops pending toggles/decisions whose date
    // is not today, so a tap can never land on the wrong day.
    private static String todayKey() {
        try {
            return new java.text.SimpleDateFormat("yyyy-MM-dd",
                    java.util.Locale.US).format(new java.util.Date());
        } catch (Exception e) {
            return "";
        }
    }

    private void appendPendingGoal(String prefsKey, String arrayKey, String value) {
        try {
            android.content.SharedPreferences prefs =
                    getSharedPreferences(GOAL_PREFS, MODE_PRIVATE);
            String raw = prefs.getString(prefsKey, null);
            JSONObject obj;
            org.json.JSONArray arr;
            String today = todayKey();
            if (raw != null) {
                obj = new JSONObject(raw);
                if (!today.equals(obj.optString("date", ""))) {
                    obj = new JSONObject();
                    obj.put("date", today);
                    arr = new org.json.JSONArray();
                } else {
                    arr = obj.optJSONArray(arrayKey);
                    if (arr == null) arr = new org.json.JSONArray();
                }
            } else {
                obj = new JSONObject();
                obj.put("date", today);
                arr = new org.json.JSONArray();
            }
            // Decisions are recorded once per quest (a quest can only
            // complete once a day); toggles keep every tap in order —
            // tap on then off must net to zero, so duplicates stay.
            if ("quests".equals(arrayKey)) {
                boolean seen = false;
                for (int i = 0; i < arr.length(); i++) {
                    if (value.equals(arr.optString(i))) { seen = true; break; }
                }
                if (seen) return;
            }
            arr.put(value);
            obj.put(arrayKey, arr);
            prefs.edit().putString(prefsKey, obj.toString()).apply();
        } catch (Exception ignored) {}
    }

    private String pendingGoalTogglesJson() {
        try {
            android.content.SharedPreferences prefs =
                    getSharedPreferences(GOAL_PREFS, MODE_PRIVATE);
            String raw = prefs.getString(GOAL_PENDING_TOGGLES, null);
            if (raw == null) return "[]";
            JSONObject obj = new JSONObject(raw);
            if (!todayKey().equals(obj.optString("date", ""))) return "[]";
            org.json.JSONArray arr = obj.optJSONArray("kinds");
            return arr == null ? "[]" : arr.toString();
        } catch (Exception e) {
            return "[]";
        }
    }

    // Called from the board's ACCEPT / DECLINE buttons (after the
    // 390ms vanish animation): stop the alarm loop, clear the
    // notification, and open the app, which applies the decision in
    // the web app (quest_decision extra). One tap only — decideQuest in
    // the web app ignores a second decision for the same quest today.
    private class AlarmBridge {
        // v5.7.15: the board's sounds, played natively (SoundPool).
        @JavascriptInterface
        public void playBoardSound(final String clip) {
            playBoardSoundImpl(clip);
        }

        @JavascriptInterface
        public void decide(final String act) {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    decideQuest(act);
                }
            });
        }

        // v5.7.22: goal board — a row was tapped. Record the tap in
        // SharedPreferences (in order) so MainActivity can apply the
        // app's own toggleGoal(kind) (±2 XP) exactly as if the row
        // had been tapped in §3. The board's own UI already flipped.
        @JavascriptInterface
        public void toggleGoalRow(final String kind) {
            // v5.7.23: TEST mode writes nothing — a preview tap must
            // never reach the app state (defense in depth: the board
            // JS already skips the call, this is the second layer).
            if (testMode) return;
            if (kind == null) return;
            if (!"push".equals(kind) && !"sit".equals(kind)
                    && !"squat".equals(kind) && !"run".equals(kind)) return;
            appendPendingGoal(GOAL_PENDING_TOGGLES, "kinds", kind);
        }

        // v5.7.22: goal board — a goal quest's goals are all done.
        // Recorded once (deduped); MainActivity decides it through
        // the existing quest-decision path (+10 XP, +10 Gold, +2 HP).
        @JavascriptInterface
        public void goalQuestComplete(final String qid) {
            // v5.7.23: TEST mode writes nothing (second layer — the
            // board JS already skips the call in test mode).
            if (testMode) return;
            if (!"workout".equals(qid) && !"run".equals(qid)) return;
            appendPendingGoal(GOAL_PENDING_DECISIONS, "quests", qid);
            // v5.7.45: record the decision NOW (committed + claimed),
            // not when MainActivity later consumes the pending
            // entry — no alarm copy may ring a completed goal quest
            // in between.
            QuestReceiver.recordQuestDecision(QuestAlarmActivity.this, qid);
            QuestReceiver.cancelQuestAlarm(QuestAlarmActivity.this, qid);
        }

        // v5.7.22: goal board — the pending toggles recorded so far,
        // so the board can seed its rows with the true current state
        // (localStorage + taps from an earlier board open that was
        // closed before MainActivity applied them).
        @JavascriptInterface
        public String pendingGoalToggles() {
            return pendingGoalTogglesJson();
        }

        // v5.7.22: goal board — close the window. "dismiss": a quest
        // is done — stop the alarm loop and open the app, which
        // applies the pending toggles + decisions. "keep": tap
        // outside / Back — close the window only, the alarm keeps
        // ringing (like the task board's Back); the pending state
        // waits for the next app open.
        @JavascriptInterface
        public void closeGoalBoard(final String mode) {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    closeGoalBoardWindow(mode);
                }
            });
        }

        // v5.7.25: the level-up board has no ACCEPT/DECLINE and no
        // decision — tapping the board (or Back) just dismisses it.
        // If an alarm loop were running it stops here too (none is
        // expected for a level-up, but the call is safe either way).
        @JavascriptInterface
        public void dismissLevelUpBoard() {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    QuestReceiver.dismissAlarm(QuestAlarmActivity.this);
                    finish();
                }
            });
        }
    }

    // v5.7.22: close the goal board window (see the bridge above).
    private void closeGoalBoardWindow(String mode) {
        if ("dismiss".equals(mode)) {
            QuestReceiver.dismissAlarm(this, questId);
            try {
                NotificationManager nm =
                        (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
                if (nm != null) nm.cancel(questId, 1);
            } catch (Exception ignored) {}
            // v5.7.23: TEST mode — just stop the loop and close. The
            // user is already in the app (they tapped the test button
            // there); re-launching MainActivity with a "goaltest"
            // ringing_quest would be noise, and there is no pending
            // state to apply (the preview wrote nothing).
            if (!testMode) {
                Intent open = new Intent(this, MainActivity.class);
                open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                        | Intent.FLAG_ACTIVITY_CLEAR_TOP
                        | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                open.putExtra("ringing_quest", questId);
                open.putExtra("show_quest_info", true);
                startActivity(open);
            }
        }
        finish();
    }

    private void decideQuest(String act) {
        // Message mode: just dismiss (and stop any alarm loop that is
        // running) and close the window — the user is already in
        // MainActivity, so there is no quest decision to apply.
        if (messageMode) {
            QuestReceiver.dismissAlarm(this);
            finish();
            return;
        }
        // v5.7.45: record + claim the decision immediately, before
        // MainActivity/JS applies it, so no copy can re-ring.
        QuestReceiver.recordQuestDecision(this, questId);
        QuestReceiver.cancelQuestAlarm(this, questId);
        QuestReceiver.dismissAlarm(this, questId);
        try {
            NotificationManager nm =
                    (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(questId, 1);
        } catch (Exception ignored) {}
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_CLEAR_TOP
                | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        open.putExtra("ringing_quest", questId);
        open.putExtra("quest_decision", act);
        if (saitama) open.putExtra("show_quest_info", true);
        startActivity(open);
        finish();
    }

    // v5.7.45: a second quest alarm while a board is open must
    // replace the board identity, never reuse the stale quest.
    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        recreate();
    }

    @Override
    public void onBackPressed() {
        // v5.7.25: the level-up board has no decision at all — Back
        // just dismisses it (and stops any alarm loop, none expected).
        if (levelUpMode) {
            QuestReceiver.dismissAlarm(this);
            finish();
            return;
        }
        // Close the window only — the alarm keeps ringing until it is
        // stopped (notification tap/swipe, or ACCEPT/DECLINE).
        finish();
    }

    @Override
    protected void onDestroy() {
        boardSoundHandler.removeCallbacksAndMessages(null);
        if (boardSounds != null) {
            try { boardSounds.release(); } catch (Exception ignored) {}
            boardSounds = null;
        }
        if (webView != null) {
            try {
                webView.stopLoading();
                webView.removeJavascriptInterface("AndroidAlarm");
                webView.destroy();
            } catch (Exception ignored) {}
            webView = null;
        }
        super.onDestroy();
    }
}


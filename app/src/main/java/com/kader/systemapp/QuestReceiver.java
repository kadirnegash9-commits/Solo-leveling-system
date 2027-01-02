package com.kader.systemapp;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import java.util.Calendar;
import java.util.Locale;

/**
 * Posts a quest reminder at each daily-plan time and (re)arms the alarms.
 * Wiring: AndroidManifest declares the receiver (+ BOOT_COMPLETED) and the
 * SCHEDULE_EXACT_ALARM / RECEIVE_BOOT_COMPLETED / USE_FULL_SCREEN_INTENT /
 * VIBRATE permissions; MainActivity calls QuestReceiver.scheduleAll(this)
 * in onCreate. Every delivered reminder re-arms all alarms, so the chain
 * survives even if the app is not opened daily.
 * Alarms use AlarmManager.setAlarmClock: the system treats them as real
 * clock alarms (status-bar alarm icon, fires exactly even in Doze, needs
 * NO exact-alarm permission), and the reminder posts as an alarm-category
 * notification with the alarm ringtone, vibration and a full-screen intent
 * — it rings like a clock alarm. Times/titles must match BASE_QUESTS in
 * app/src/main/assets/index.html. BOOT_COMPLETED re-arms after a reboot.
 * v5.6.4 (2026-11-09): Mon 2026-11-09 Fajr 05:00 + Gym 06:00 never
 * fired and Breakfast 07:00 fired ~20 min late, after 3 app updates
 * Sunday evening — the chain had no re-arm on update and no watchdog,
 * so lost alarms stayed lost (re-opening the app Monday morning could
 * not bring them back: a 07:20 re-arm pushes Fajr to Tue, Gym to Wed).
 * Now: MY_PACKAGE_REPLACED re-arms after every update, a 30-min
 * watchdog re-arms any missing alarm, every delivery re-arms the
 * chain FIRST (even a skipped one), and MainActivity re-arms on
 * every foreground (onResume), not just onCreate.
 * Saturday rule (boss correction 2027-01-02, v5.7.57): on Saturday
 * only the 5 prayers (subhi/zuhr/asr/maghrib/isha) fire, no sport —
 * all other quests are excused that day, their alarms move to Sunday.
 * Day rules (boss, v5.7.29; v5.7.38 correction 2026-11-27 — boss confirmed
 * "Awu tikikkil siraawu"): Morning Workout Sun/Tue/Thu ONLY (Saitama);
 * Outdoor Running Sun/Tue/Thu; Home Resistance Band Workout + Quran
 * Mon/Wed/Fri; Active Rest Saturday only; Shower/Breakfast + School Mon-Fri.
 * v5.7.20 (boss, 2026-11-11): the v5.7.19 middle fix is CONFIRMED
 * WORKING (his video shows the board in the middle with the v5.7.19
 * marker), but a REAL quest alarm (Asr 15:35) did NOT pop the board
 * up — only the small notification pill showed, because a
 * full-screen-intent notification only takes over a LOCKED screen;
 * unlocked, it is just a heads-up pill. Now notifyQuest() launches
 * QuestAlarmActivity DIRECTLY (startActivity, NEW_TASK — the
 * setAlarmClock exemption allows it when the alarm fires), with the
 * notification kept as fallback. Board, sounds, XP, arming unchanged.
 */
public class QuestReceiver extends BroadcastReceiver {

    // Alarm-style channel: HIGH importance + alarm sound + vibration, so a
    // quest reminder rings like a clock alarm (and bypasses Do Not Disturb).
    // v2.2 used "solo_leveling" (DEFAULT importance, silent in DND) — deleted.
    public static final String CHANNEL_ID = "solo_leveling_alarm";
    // v4.6: alarm notifications post on this channel, created with NO
    // sound — the looping MediaPlayer is the only sound. (On Android 8+
    // a notification's sound comes from its channel; Builder.setSound(null)
    // falls back to the channel sound, so a silent channel is the only
    // deterministic way to silence it.)
    public static final String SILENT_CHANNEL_ID = "solo_leveling_alarm_silent";
    private static final String OLD_CHANNEL_ID = "solo_leveling";
    // Channel sound can't change after creation (Android restores the
    // deleted channel's old sound when recreated with the same ID), so
    // every sound change gets a NEW channel ID (boss, 2026-11-07).
    private static final String KEY_CHANNEL_VER = "alarm_channel_ver";
    public static String currentChannelId(Context context) {
        int v = 0;
        try {
            v = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_CHANNEL_VER, 0);
        } catch (Exception ignored) {}
        return v <= 0 ? CHANNEL_ID : CHANNEL_ID + "_v" + v;
    }
    public static final String ACTION_QUEST = "com.kader.systemapp.QUEST_REMINDER";
    // Sent when the alarm notification is swiped away — stop the loop.
    public static final String ACTION_STOP_ALARM = "com.kader.systemapp.STOP_ALARM";
    // v5.6.4 watchdog: fires every 30 min and re-arms any missing quest
    // alarm (see scheduleWatchdog). Distinct request code (900) so the
    // cancel sweep in scheduleAll (codes 100-131) never touches it.
    public static final String ACTION_WATCHDOG = "com.kader.systemapp.ALARM_WATCHDOG";
    private static final int WATCHDOG_CODE = 900;
    private static final long WATCHDOG_INTERVAL_MS = 30 * 60 * 1000;
    // v5.7.40 (boss 2026-12-05): every quest alarm gets a BACKUP alarm
    // 2 minutes later (codes 1000+i). Sat 2026-12-05 the 5:00 Subhi
    // alarm never rang but the 5:30 one did — the primary was lost
    // (process killed before the loop could ring, leaving only the
    // silent notification). The backup re-rings the full alarm
    // unless the primary provably rang (loop playing in this
    // process, or the alarm notification already dismissed).
    public static final String ACTION_QUEST_BACKUP = "com.kader.systemapp.QUEST_REMINDER_BACKUP";
    private static final int BACKUP_CODE_BASE = 1000;
    // v5.7.43 (boss 2026-12-08: "ALL backups at the exact time,
    // none late"): both backups now fire at the quest minute
    // itself (delay 0), alongside the primary and the twin. The
    // receiver checks (decided / loop playing / dismissed / ring
    // started within 90 s) keep every extra copy silent when the
    // primary rings normally.
    private static final long BACKUP_DELAY_MS = 0;
    private static final String KEY_SHOWN_PREFIX = "alarm_shown_";
    // v5.7.41 (boss, 2026-12-08 — the 6:45 Shower/Breakfast alarm
    // never rang): the backup's old silence rule inferred "he
    // dismissed it" from the notification being gone — a
    // notification can also vanish without any dismissal (process
    // kill, OEM cleanup), and then BOTH primary and backup stayed
    // silent. The backup now trusts only explicit proof: quest
    // decided today, loop audibly playing right now, or an explicit
    // dismissal stamp newer than the ring stamp. Plus: a second
    // backup at +7 min, a 10-min anchor window (a primary delivered
    // >2 min late used to overwrite today's backup with tomorrow's),
    // and an alarm-volume guard so a ring is never silent.
    private static final int BACKUP2_CODE_BASE = 2000;
    private static final long BACKUP2_DELAY_MS = 0;
    // v5.7.42 (boss 2026-12-08: "make it ring at its own time"):
    // a TWIN alarm at the EXACT quest time, alongside the primary.
    // If the primary's delivery is lost, the twin rings at the same
    // minute instead of waiting for the +2 min backup. The twin
    // uses the backup receiver path (decided / loop-playing /
    // dismissed / ring-just-started checks), so when the primary
    // rings normally the twin stays silent. The +2/+7 backups
    // remain as later safety nets.
    private static final int TWIN_CODE_BASE = 3000;
    private static final long ANCHOR_WINDOW_MS = 10 * 60 * 1000;
    private static final String KEY_DISMISSED_PREFIX = "alarm_dismissed_";
    private static final String KEY_RINGING_QUEST = "ringing_quest_id";
    // v5.7.45 (boss 2026-12-13): atomic one-ring claim, keyed by
    // quest + DATE (alarm_claim_yyyy-MM-dd_<quest>). The first copy
    // to reach notifyQuest commits this marker to disk BEFORE any
    // sound/banner; every other copy for the same quest+date —
    // primary, twin, backups, late/stale deliveries — sees the
    // claim (or the decided/dismissed state) and stays silent.
    // The old v5.7.44 claim was only a 90-second shown stamp that
    // stopped silencing copies once the loop/notification was gone,
    // and the primary path bypassed the dismissed check entirely.
    private static final String KEY_CLAIM_PREFIX = "alarm_claim_";
    private static final Object CLAIM_LOCK = new Object();
    // Freshness guard: a copy delivered more than 2 minutes after
    // its scheduled occurrence for an already handled quest
    // (decided / claimed / dismissed) must never ring.
    private static final long FRESHNESS_MS = 2 * 60 * 1000;

    // {id, HH:MM, title} — same order/times as the web quests
    // v5.7.29 (boss 2026-11-19): the 23-quest daily routine replaces
    // the 13-quest list. v5.7.32 (boss 2026-11-20): 7 quests deleted —
    // 16 remain. v5.7.46 (boss 2026-12-13): restshower Sun-Fri replaces
    // the weekday breakfast quest — still 16. Times match index.html
    // BASE_QUESTS exactly.
    public static final String[][] QUESTS = {
            {"subhi", "05:00", "Subhi Prayer"},
            {"workout", "05:30", "Saitama Daily Routine - Dips, Pull-Ups, Push-Ups, Squats & Six Pack"},
            {"saitama-sun", "05:30", "Saitama Daily Routine"}, // v5.7.51: Sunday Saitama before the run
            {"run", "06:00", "Outdoor Running - 2.5km"},
            {"dumbbell", "06:15", "Dumbbell Training"}, // v5.7.51: Mon/Wed/Fri 06:15-07:00
            {"activerest", "05:30", "Active Rest & Light Stretching"},
            // v5.7.46 (boss 2026-12-13): Rest and Take Shower at
            // 06:45 EVERY day Sun-Fri (never Saturday), replacing the
            // weekday "Shower, Breakfast & Prep" (breakfast) quest —
            // one 06:45 shower quest only. v5.7.45 had it Sunday-only.
            {"restshower", "06:45", "Rest and Take Shower"},
            {"school", "07:20", "School"}, // v5.7.51: school alarm 07:20
            {"zuhr", "12:35", "Zuhri Prayer"},
            {"deepstudy", "14:00", "School Study"}, // v5.7.51: 14:00-15:30 Sun-Fri; notes quest deleted (stale copies cancelled below, unknown ids never ring)
            {"asr", "15:35", "Asri Prayer"},
            {"english", "16:20", "English Study - Vocabulary & Review"},
            {"englishtalk", "17:00", "English Pronunciation & Speaking"}, // v5.7.51: speaking 17:00-18:00 Sun-Fri
            {"maghrib", "18:05", "Maghrib Prayer"},
            {"isha", "19:10", "Isha Prayer"},
            {"sleep", "21:30", "Sleep"}
    };

    // v5.7.33 (boss 2026-11-21): the PUBG STOP alarms are DELETED
    // completely — the Part 1 stop alarm (code 200, 18:00) and the Part 2
    // stop alarm (code 201, deleted in v5.7.32) are both gone, so the
    // 6:00 PM stop board never rings again. v5.7.54 (boss
    // 2026-12-27): the PUBG Part 1 QUEST itself is also DELETED —
    // its already-armed copies are cancelled in scheduleAll below.
    // Any already-armed 200/201 is cancelled in scheduleAll below
    // (stale-cancel, FLAG_NO_CREATE), so it dies on first launch after
    // install. The stop-board display path (habitIndexForQuest returns
    // -1 -> title-only board) can no longer be reached by any alarm.

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        // Phone restarted: re-arm all quest alarms, no notification.
        // v5.7.37: also re-enqueue the WorkManager re-arm — a reboot
        // can drop the periodic work, and boot is the earliest chance
        // to restore it without any app open.
        if (Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())
                || Intent.ACTION_TIME_CHANGED.equals(intent.getAction())
                || Intent.ACTION_DATE_CHANGED.equals(intent.getAction())
                || Intent.ACTION_TIMEZONE_CHANGED.equals(intent.getAction())) {
            // v5.7.40: clock/date/timezone changes shift every alarm
            // time — re-arm so no quest alarm keeps a stale trigger.
            scheduleAll(context);
            AlarmRearmWorker.enqueueRearmWork(context);
            return;
        }
        // v5.6.4: app updated — re-arm all quest alarms (and the
        // watchdog). An update can clear alarms, and without this the
        // chain stays dead until the app is opened (this is how Fajr
        // 05:00 + Gym 06:00 were lost on Mon 2026-11-09 after 3
        // updates Sunday evening).
        // v5.7.37: also re-enqueue the WorkManager re-arm here — HiOS
        // often never delivers MY_PACKAGE_REPLACED at all, and when it
        // does, the update may have dropped the periodic work too.
        if (Intent.ACTION_MY_PACKAGE_REPLACED.equals(intent.getAction())) {
            scheduleAll(context);
            AlarmRearmWorker.enqueueRearmWork(context);
            return;
        }
        // v5.6.4 watchdog: re-arm any missing quest alarm (scheduleAll
        // also re-arms the watchdog itself, so the check repeats).
        // v5.7.37: also re-enqueue the WorkManager re-arm — the
        // watchdog is the chain's own self-repair, so it restores the
        // periodic work whenever it fires.
        if (ACTION_WATCHDOG.equals(intent.getAction())) {
            scheduleAll(context);
            AlarmRearmWorker.enqueueRearmWork(context);
            return;
        }
        // Alarm notification swiped away: the alarm is dismissed — stop
        // the looping sound. Nothing else to do (alarms stay armed).
        if (ACTION_STOP_ALARM.equals(intent.getAction())) {
            // v5.7.45: the delete intent names its quest, so a swipe
            // stamps THAT quest even if a newer quest overwrote the
            // single ringing_quest_id in the meantime.
            dismissAlarm(context, intent.getStringExtra("quest_id"));
            return;
        }
        // v5.7.40: backup alarm (+2 min after the primary). Re-arm
        // first (same as the primary path), then ring ONLY if the
        // primary did not provably ring: stay silent when the quest
        // was decided, the loop is playing in this process, or the
        // alarm notification is already gone (he dismissed it).
        // Otherwise the primary was lost — ring the full alarm now.
        // v5.7.41: "notification gone" is no longer proof of
        // dismissal — only an explicit dismissal stamp (tap, swipe,
        // ACCEPT/DECLINE) newer than the ring stamp silences the
        // backup. The +7 min second backup uses this same path.
        if (ACTION_QUEST_BACKUP.equals(intent.getAction())) {
            scheduleAll(context);
            String bid = intent.getStringExtra("quest_id");
            String btitle = intent.getStringExtra("quest_title");
            if (btitle == null) return;
            if ("school".equals(bid)) {
                int dow = Calendar.getInstance().get(Calendar.DAY_OF_WEEK);
                if (dow == Calendar.SATURDAY || dow == Calendar.SUNDAY) return;
            }
            if (bid != null && wasDecidedToday(context, bid)) return;
            if (isLoopPlaying()) return;
            if (wasDismissedAfterShown(context, bid)) return;
            // v5.7.42: the exact-time twin fires in the same minute
            // as the primary — if this quest's ring started within
            // the last 90 s, the primary (or twin) already rang and
            // the loop may still be starting up. Stay silent. The
            // +2 min backup fires after this window, so it is not
            // affected.
            if (ringStartedRecently(context, bid)) return;
            boolean rang = notifyQuest(context, bid == null ? "quest" : bid, btitle,
                    intent.getLongExtra("scheduled_for", 0));
            if (rang && "english".equals(bid)) {
                speakMotivation(context, goAsync(), bid);
            }
            return;
        }
        String id = intent.getStringExtra("quest_id");
        String title = intent.getStringExtra("quest_title");
        // v5.6.4: re-arm the chain FIRST, before any early return below
        // (weekend school, null title) — a skipped delivery must not
        // break the chain. The alarm that just fired is already spent,
        // so cancelling + re-arming it here only sets its next day.
        scheduleAll(context);
        if (title == null) return;
        // Weekends = no school (his daily-plan rule)
        if ("school".equals(id)) {
            int dow = Calendar.getInstance().get(Calendar.DAY_OF_WEEK);
            if (dow == Calendar.SATURDAY || dow == Calendar.SUNDAY) return;
        }
        // v5.7.30 (boss, 2026-11-20 — "not only quests, the whole
        // plan"): he enters the app HIMSELF before an item's alarm
        // time and accepts/declines it — then that item's alarm must
        // NOT ring. The decision is recorded in SharedPreferences
        // when it is made (MainActivity bridge), so the receiver can
        // read it here without a WebView. The re-arm above already
        // ran, so the chain is intact and the skip only silences
        // today — tomorrow the item alarms again as normal.
        if (id != null && wasDecidedToday(context, id)) return;
        boolean rang = notifyQuest(context, id == null ? "quest" : id, title,
                intent.getLongExtra("scheduled_for", 0));
        // English quest: speak a motivational phrase out loud (boss,
        // 2026-11-07). The Alarm Test button speaks too, so he can
        // hear the voice today instead of waiting for 16:20.
        if (rang && ("english".equals(id) || "alarmtest".equals(id))) {
            speakMotivation(context, goAsync(), id);
        }
    }

    // English motivation, spoken out loud by the phone (boss, 2026-11-07).
    // One phrase per day, rotating. If the phone has no English voice
    // data, this silently does nothing — the alarm still rings.
    private static final String[] MOTIVATION = {
            "Rise and shine! Time for your English lesson. Every word you learn makes you stronger. Arise!",
            "Your English grows a little every single day. Open the app and learn. You can do it!",
            "Small steps every day lead to big changes. English time, forty minutes. Let's go!",
            "Discipline beats motivation. English time is now. You are becoming a hunter of words!",
            "Soon you will speak English with your squad. Today's lesson starts now. Arise!"
    };
    private static final String MOTIVATION_TEST =
            "This is a test. Your English alarm will speak like this. Arise!";

    private static void speakMotivation(final Context context,
                                        final PendingResult pending, String id) {
        final Handler handler = new Handler(Looper.getMainLooper());
        final TextToSpeech[] ttsHolder = new TextToSpeech[1];
        final boolean[] finished = new boolean[1];
        final Runnable finish = new Runnable() {
            @Override public void run() {
                if (finished[0]) return;
                finished[0] = true;
                try {
                    if (ttsHolder[0] != null) { ttsHolder[0].stop(); ttsHolder[0].shutdown(); }
                } catch (Exception ignored) {}
                try { pending.finish(); } catch (Exception ignored) {}
            }
        };
        // Safety net: never hold the receiver more than 25 seconds.
        handler.postDelayed(finish, 25_000);
        final String phrase = "alarmtest".equals(id)
                ? MOTIVATION_TEST
                : MOTIVATION[Calendar.getInstance().get(Calendar.DAY_OF_YEAR) % MOTIVATION.length];
        try {
            ttsHolder[0] = new TextToSpeech(context.getApplicationContext(),
                    new TextToSpeech.OnInitListener() {
                @Override public void onInit(int status) {
                    final TextToSpeech tts = ttsHolder[0];
                    if (status != TextToSpeech.SUCCESS || tts == null) {
                        handler.post(finish);
                        return;
                    }
                    try {
                        tts.setLanguage(Locale.ENGLISH);
                        tts.setAudioAttributes(new AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_ALARM)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build());
                        tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                            @Override public void onStart(String utteranceId) {}
                            @Override public void onDone(String utteranceId) { handler.post(finish); }
                            @Override public void onError(String utteranceId) { handler.post(finish); }
                        });
                        // Let the alarm ringtone start first, then speak.
                        handler.postDelayed(new Runnable() {
                            @Override public void run() {
                                try {
                                    if (finished[0]) return;
                                    ttsHolder[0].speak(phrase, TextToSpeech.QUEUE_FLUSH, null, "solo-english");
                                } catch (Exception e) { handler.post(finish); }
                            }
                        }, 2000);
                    } catch (Exception e) { handler.post(finish); }
                }
            });
        } catch (Exception e) { handler.post(finish); }
    }

    // v5.7.26 watchdog (boss, 2026-11-12): Thu 2026-11-12 the English
    // 14:30 alarm rang but the Asr 15:35 alarm never fired — and NO new
    // version was installed. The watchdog is the only self-repair, and
    // it used setExactAndAllowWhileIdle, which needs the exact-alarm
    // permission and can be deferred in Doze — so a lost alarm stayed
    // lost until the app opened. Now the watchdog uses setAlarmClock,
    // the same mechanism as the quest alarms (exact even in Doze, needs
    // no exact-alarm permission). It fires on its own, calls
    // scheduleAll (which re-arms the quest alarms AND this watchdog),
    // so the chain repairs itself within 30 minutes of any break.
    // Request code 900, outside the cancel sweep (100-131), so the
    // sweep never kills the watchdog.
    public static void scheduleWatchdog(Context context) {
        AlarmManager am = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        Intent intent = new Intent(context, QuestReceiver.class);
        intent.setAction(ACTION_WATCHDOG);
        PendingIntent pi = PendingIntent.getBroadcast(context, WATCHDOG_CODE, intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        long when = System.currentTimeMillis() + WATCHDOG_INTERVAL_MS;
        PendingIntent showApp = PendingIntent.getActivity(context, 0,
                new Intent(context, MainActivity.class),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        am.setAlarmClock(new AlarmManager.AlarmClockInfo(when, showApp), pi);
    }

    /** One-off test alarm, 120s from now, through the exact same code path
     * as the real quest alarms — proves whether alarms fire on this phone. */
    public static void scheduleTestAlarm(Context context) {
        AlarmManager am = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        Intent intent = new Intent(context, QuestReceiver.class);
        intent.setAction(ACTION_QUEST);
        intent.putExtra("quest_id", "alarmtest");
        intent.putExtra("quest_title", "notification test"); // v5.7.15: boss — the test board must typewrite "notification test"
        PendingIntent pi = PendingIntent.getBroadcast(context, 999, intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        long when = System.currentTimeMillis() + 120_000;
        PendingIntent showApp = PendingIntent.getActivity(context, 0,
                new Intent(context, MainActivity.class),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        am.setAlarmClock(new AlarmManager.AlarmClockInfo(when, showApp), pi);
    }

    /** v5.7.23: one-off GOAL test alarm, 60s from now — the same code
     * path as the real Saitama alarms (setAlarmClock), but quest_id
     * "goaltest": the goal board opens in TEST mode (a preview — it
     * writes NO state). The boss taps "Goal Test (1 min)" in §6 to
     * see the goal board now instead of waiting for Thu 05:30. */
    public static void scheduleGoalTestAlarm(Context context) {
        AlarmManager am = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        Intent intent = new Intent(context, QuestReceiver.class);
        intent.setAction(ACTION_QUEST);
        intent.putExtra("quest_id", "goaltest");
        intent.putExtra("quest_title", "Goal test");
        PendingIntent pi = PendingIntent.getBroadcast(context, 998, intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        long when = System.currentTimeMillis() + 60_000;
        PendingIntent showApp = PendingIntent.getActivity(context, 0,
                new Intent(context, MainActivity.class),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        am.setAlarmClock(new AlarmManager.AlarmClockInfo(when, showApp), pi);
    }

    /** v5.7.25: one-off LEVEL-UP test alarm, 60s from now — the same
     * code path as the real quest alarms (setAlarmClock), but quest_id
     * "leveluptest": the level-up board opens in TEST mode (a preview
     * with the sample deed "You done your Goal" — it writes NO state).
     * The boss taps "Level Up Test (1 min)" in §6 to see the level-up
     * board now instead of waiting for his next real level-up. */
    public static void scheduleLevelUpTestAlarm(Context context) {
        AlarmManager am = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        Intent intent = new Intent(context, QuestReceiver.class);
        intent.setAction(ACTION_QUEST);
        intent.putExtra("quest_id", "leveluptest");
        intent.putExtra("quest_title", "Level up test");
        PendingIntent pi = PendingIntent.getBroadcast(context, 997, intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        long when = System.currentTimeMillis() + 60_000;
        PendingIntent showApp = PendingIntent.getActivity(context, 0,
                new Intent(context, MainActivity.class),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        am.setAlarmClock(new AlarmManager.AlarmClockInfo(when, showApp), pi);
    }

    // Saturday: prayers ONLY (boss correction 2027-01-02, v5.7.57 —
    // Saturday no sport at all: no Saitama, no Active Rest). All
    // other quests are excused on Saturday — no alarm that day.
    private static boolean isSaturdayAllowed(String id) {
        return "subhi".equals(id) || "zuhr".equals(id) || "asr".equals(id)
                || "maghrib".equals(id) || "isha".equals(id);
    }

    // v5.7.29 day rules (boss's routine — 16 quests since v5.7.32):
    // v5.7.38 (boss 2026-11-27, confirmed "Awu tikikkil siraawu"):
    // workout (Morning Workout, Saitama) is Sun/Tue/Thu ONLY — Fri
    // Nov 27 the app wrongly showed it on a Resistance day, next to
    // the 6:00 bandworkout. Mon/Wed/Fri = bandworkout only.
    // - workout (Morning Workout): Sun/Tue/Thu
    // - run (Outdoor Running): Sun/Tue/Thu
    // - bandworkout (Home Resistance Band + Quran): Mon/Wed/Fri
    // - activerest: Saturday only
    // - restshower: Sun-Fri (v5.7.46 — every day except Saturday)
    // - school: Mon-Fri (no Sat/Sun)
    // - everything else: every day (Saturday filtered above)
    private static boolean isAllowedOn(Calendar cal, String id) {
        int dow = cal.get(Calendar.DAY_OF_WEEK);
        if (dow == Calendar.SATURDAY) {
            return isSaturdayAllowed(id);
        }
        if ("activerest".equals(id)) return false; // v5.7.57: removed — never rings (Sat = prayers only)
        if ("workout".equals(id)) {                // v5.7.57 (boss 2027-01-02): Saitama Mon-Fri only (Sun = saitama-sun, Sat = prayers only, handled above)
            return dow != Calendar.SUNDAY;
        }
        if ("run".equals(id) || "saitama-sun".equals(id)) { // v5.7.48 run Sun only; v5.7.51 Saitama Sun too
            return dow == Calendar.SUNDAY;
        }
        if ("dumbbell".equals(id)) {               // v5.7.51: Mon/Wed/Fri only
            return dow == Calendar.MONDAY || dow == Calendar.WEDNESDAY
                    || dow == Calendar.FRIDAY;
        }
        if ("restshower".equals(id)) {
            // v5.7.46: Sun-Fri (Saturday filtered by keep-list above)
            return dow >= Calendar.SUNDAY && dow <= Calendar.FRIDAY;
        }
        if ("school".equals(id)) {
            return dow != Calendar.SUNDAY; // Mon-Fri (Sat handled above)
        }
        return true;
    }

    /** Arm one alarm per quest for its next occurrence (today, else the next
     * allowed day — Saturday skips every quest except prayer + sport). */
    public static void scheduleAll(Context context) {
        AlarmManager am = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        // v5.7.36: stamp the re-arm time FIRST — every scheduleAll call
        // (app open, boot, update, watchdog, WorkManager tick, alarm
        // delivery) refreshes it, so the §6 "Alarms armed" line always
        // shows how recently the chain was armed. A stale stamp on a
        // screenshot after a missed alarm proves the chain was dead.
        try {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit().putLong(KEY_LAST_REARM, System.currentTimeMillis()).apply();
        } catch (Exception ignored) {}
        // v5.7.16 (2026-11-11): ARM FIRST, cancel stale codes AFTER.
        // v5.4.1-v5.7.15 cancelled EVERY old quest alarm first and then
        // re-armed — if the process was killed mid-way (exactly what an
        // app update does: the system kills the app, and HiOS may never
        // deliver MY_PACKAGE_REPLACED), the alarms were left CANCELLED
        // with no re-arm, and the chain stayed dead until the app was
        // opened. That is how the Zuhr 12:35 alarm was lost on Wed
        // 2026-11-11 minutes after the v5.7.15 install. Arming first
        // (FLAG_UPDATE_CURRENT overwrites each code's PendingIntent in
        // place) means there is NEVER a window with no alarms armed —
        // a kill mid-way leaves the old (or new) alarms standing, never
        // nothing. Stale codes are cancelled only after the new list is
        // armed (see below). Runs on every scheduleAll call (app open,
        // boot, each delivery), so it is idempotent and a removed quest
        // can never fire again.
        for (int i = 0; i < QUESTS.length; i++) {
            String[] q = QUESTS[i];
            // v5.7.57: activerest removed (Saturday = prayers only).
            // Entry kept so quest indices/alarm codes do not shift;
            // never armed — stale copies cancelled below.
            if ("activerest".equals(q[0])) continue;
            int hour = Integer.parseInt(q[1].substring(0, 2));
            int minute = Integer.parseInt(q[1].substring(3, 5));
            Calendar cal = Calendar.getInstance();
            while (!isAllowedOn(cal, q[0])) {
                cal.add(Calendar.DAY_OF_YEAR, 1);
            }
            cal.set(Calendar.HOUR_OF_DAY, hour);
            cal.set(Calendar.MINUTE, minute);
            cal.set(Calendar.SECOND, 0);
            cal.set(Calendar.MILLISECOND, 0);
            if (cal.getTimeInMillis() <= System.currentTimeMillis()) {
                do {
                    cal.add(Calendar.DAY_OF_YEAR, 1);
                } while (!isAllowedOn(cal, q[0]));
            }
            Intent intent = new Intent(context, QuestReceiver.class);
            intent.setAction(ACTION_QUEST);
            // v5.7.45: quest-specific data URI — PendingIntent
            // identity includes data, so no two quests' alarms can
            // ever overwrite each other's extras.
            intent.setData(Uri.parse("solo://quest/" + q[0] + "/primary"));
            intent.putExtra("quest_id", q[0]);
            String title = q[2];
            intent.putExtra("quest_title", title);
            // v5.7.45: the occurrence this copy belongs to — the
            // receiver's freshness guard uses it to silence stale
            // deliveries for already handled quests.
            intent.putExtra("scheduled_for", cal.getTimeInMillis());
            PendingIntent pi = PendingIntent.getBroadcast(context, 100 + i, intent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            // Real clock alarm: exact even in Doze, shows the alarm icon,
            // needs no exact-alarm permission. Tapping the icon opens the app.
            PendingIntent showApp = PendingIntent.getActivity(context, 0,
                    new Intent(context, MainActivity.class),
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            am.setAlarmClock(
                    new AlarmManager.AlarmClockInfo(cal.getTimeInMillis(), showApp), pi);
            // v5.7.40: backup alarm 2 minutes after the primary — if
            // the primary is lost (process killed before the loop
            // rings), the backup rings the full alarm instead. Same
            // arm-first rule: FLAG_UPDATE_CURRENT overwrites in place.
            // CRITICAL: when scheduleAll runs AT the primary's fire
            // time (onReceive re-arms first), cal above has already
            // rolled to tomorrow — arming the backup from cal would
            // overwrite TODAY's pending backup with tomorrow's and
            // today's backup would never fire. So when today's
            // occurrence just passed (within the backup window), the
            // backup stays anchored to TODAY's occurrence + 2 min.
            // v5.7.41: the anchor window is 10 min, not 2 — a primary
            // delivered more than 2 min late used to push today's
            // backup to tomorrow. Inside the window, a backup whose
            // time already passed is armed 15 s out so it fires now
            // (the receiver still re-checks decided/dismissed/playing
            // before ringing, so an app open after a handled alarm
            // stays silent). A second backup at +7 min rides along.
            Calendar todayCal = Calendar.getInstance();
            todayCal.set(Calendar.HOUR_OF_DAY, hour);
            todayCal.set(Calendar.MINUTE, minute);
            todayCal.set(Calendar.SECOND, 0);
            todayCal.set(Calendar.MILLISECOND, 0);
            long nowMs = System.currentTimeMillis();
            long sinceToday = nowMs - todayCal.getTimeInMillis();
            // v5.7.45: never re-anchor TODAY's copies for a quest
            // that is already handled (decided / claimed / dismissed
            // today). Every scheduleAll inside the 10-minute window
            // used to arm fresh +10/+15/+30 s copies; for a handled
            // quest those copies are pure duplicate risk, so its
            // backups arm for the NEXT occurrence instead.
            boolean handledToday = wasDecidedToday(context, q[0])
                    || hasClaimToday(context, q[0])
                    || wasDismissedToday(context, q[0]);
            boolean anchorToday = isAllowedOn(todayCal, q[0])
                    && sinceToday >= 0 && sinceToday <= ANCHOR_WINDOW_MS
                    && !handledToday;
            long backupBase = anchorToday ? todayCal.getTimeInMillis() : cal.getTimeInMillis();
            Intent backup = new Intent(context, QuestReceiver.class);
            backup.setAction(ACTION_QUEST_BACKUP);
            backup.setData(Uri.parse("solo://quest/" + q[0] + "/backup"));
            backup.putExtra("quest_id", q[0]);
            backup.putExtra("quest_title", title);
            backup.putExtra("scheduled_for", backupBase);
            PendingIntent backupPi = PendingIntent.getBroadcast(context, BACKUP_CODE_BASE + i, backup,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            long backupWhen = backupBase + BACKUP_DELAY_MS;
            if (anchorToday && backupWhen <= nowMs) backupWhen = nowMs + 15_000;
            am.setAlarmClock(
                    new AlarmManager.AlarmClockInfo(backupWhen, showApp), backupPi);
            PendingIntent backup2Pi = PendingIntent.getBroadcast(context, BACKUP2_CODE_BASE + i, backup,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            long backup2When = backupBase + BACKUP2_DELAY_MS;
            if (anchorToday && backup2When <= nowMs) backup2When = nowMs + 30_000;
            am.setAlarmClock(
                    new AlarmManager.AlarmClockInfo(backup2When, showApp), backup2Pi);
            // v5.7.42: exact-time twin — same trigger minute as the
            // primary, backup receiver path. Anchored like the
            // backups: inside today's window a past twin time arms
            // 10 s out so it re-checks immediately (the receiver
            // stays silent if the primary already rang).
            PendingIntent twinPi = PendingIntent.getBroadcast(context, TWIN_CODE_BASE + i, backup,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            long twinWhen = backupBase;
            if (anchorToday && twinWhen <= nowMs) twinWhen = nowMs + 10_000;
            am.setAlarmClock(
                    new AlarmManager.AlarmClockInfo(twinWhen, showApp), twinPi);
        }
        // v5.7.33: the PUBG stop alarms are DELETED — Part 1 (code 200,
        // 18:00, deleted with this version) and Part 2 (code 201, 18:55,
        // deleted in v5.7.32). Cancel any already-armed 200/201 left over
        // from v5.7.29-32 so neither can ever fire again. FLAG_NO_CREATE:
        // only an existing one is touched. (The quest-code sweep below
        // cannot reach 200/201.)
        Intent staleStop200 = new Intent(context, QuestReceiver.class);
        staleStop200.setAction(ACTION_QUEST);
        PendingIntent staleStopPi200 = PendingIntent.getBroadcast(context, 200, staleStop200,
                PendingIntent.FLAG_NO_CREATE | PendingIntent.FLAG_IMMUTABLE);
        if (staleStopPi200 != null) {
            am.cancel(staleStopPi200);
            staleStopPi200.cancel();
        }
        Intent staleStop201 = new Intent(context, QuestReceiver.class);
        staleStop201.setAction(ACTION_QUEST);
        PendingIntent staleStopPi201 = PendingIntent.getBroadcast(context, 201, staleStop201,
                PendingIntent.FLAG_NO_CREATE | PendingIntent.FLAG_IMMUTABLE);
        if (staleStopPi201 != null) {
            am.cancel(staleStopPi201);
            staleStopPi201.cancel();
        }
        // v5.7.46: the weekday breakfast quest is DELETED (replaced by
        // restshower Sun-Fri). Cancel its already-armed copies so the
        // old 06:45 "Shower, Breakfast & Prep" can never ring next to
        // Rest and Take Shower. Breakfast was index 5 in v5.7.44
        // (codes 105/1005/2005/3005, no data URI) and index 6 in
        // v5.7.45 (codes 106/1006/2006/3006, solo://quest/breakfast
        // URIs) — cancel both variants; PendingIntent identity
        // includes the data URI, so restshower/school alarms sharing
        // codes 105/106 are untouched. FLAG_NO_CREATE: no-op when
        // absent. (notifyQuest also refuses unknown quest ids now,
        // as a safety net if a stale copy still slips through.)
        int[] staleBreakfastPrimary = {105, 106};
        for (int code : staleBreakfastPrimary) {
            for (int variant = 0; variant < 2; variant++) {
                Intent old = new Intent(context, QuestReceiver.class);
                old.setAction(ACTION_QUEST);
                if (variant == 1) {
                    old.setData(Uri.parse("solo://quest/breakfast/primary"));
                }
                PendingIntent oldPi = PendingIntent.getBroadcast(context, code, old,
                        PendingIntent.FLAG_NO_CREATE | PendingIntent.FLAG_IMMUTABLE);
                if (oldPi != null) {
                    am.cancel(oldPi);
                    oldPi.cancel();
                }
            }
        }
        int[] staleBreakfastBackup = {
                BACKUP_CODE_BASE + 5, BACKUP_CODE_BASE + 6,
                BACKUP2_CODE_BASE + 5, BACKUP2_CODE_BASE + 6,
                TWIN_CODE_BASE + 5, TWIN_CODE_BASE + 6};
        for (int code : staleBreakfastBackup) {
            for (int variant = 0; variant < 2; variant++) {
                Intent old = new Intent(context, QuestReceiver.class);
                old.setAction(ACTION_QUEST_BACKUP);
                if (variant == 1) {
                    old.setData(Uri.parse("solo://quest/breakfast/backup"));
                }
                PendingIntent oldPi = PendingIntent.getBroadcast(context, code, old,
                        PendingIntent.FLAG_NO_CREATE | PendingIntent.FLAG_IMMUTABLE);
                if (oldPi != null) {
                    am.cancel(oldPi);
                    oldPi.cancel();
                }
            }
        }
        // v5.7.51: the notes quest is DELETED (merged into School
        // Study). Cancel its already-armed copies (v5.7.50 index 11,
        // data URIs solo://quest/notes/primary|backup) so the old
        // 14:35 "Write My Notes" can never ring. FLAG_NO_CREATE;
        // notifyQuest also refuses unknown ids as a safety net.
        {
            Intent oldNotes = new Intent(context, QuestReceiver.class);
            oldNotes.setAction(ACTION_QUEST);
            oldNotes.setData(Uri.parse("solo://quest/notes/primary"));
            PendingIntent oldNotesPi = PendingIntent.getBroadcast(context, 111, oldNotes,
                    PendingIntent.FLAG_NO_CREATE | PendingIntent.FLAG_IMMUTABLE);
            if (oldNotesPi != null) { am.cancel(oldNotesPi); oldNotesPi.cancel(); }
            int[] staleNotesBackup = {BACKUP_CODE_BASE + 11, BACKUP2_CODE_BASE + 11, TWIN_CODE_BASE + 11};
            for (int code : staleNotesBackup) {
                Intent oldB = new Intent(context, QuestReceiver.class);
                oldB.setAction(ACTION_QUEST_BACKUP);
                oldB.setData(Uri.parse("solo://quest/notes/backup"));
                PendingIntent oldBPi = PendingIntent.getBroadcast(context, code, oldB,
                        PendingIntent.FLAG_NO_CREATE | PendingIntent.FLAG_IMMUTABLE);
                if (oldBPi != null) { am.cancel(oldBPi); oldBPi.cancel(); }
            }
        }
        // v5.7.54: the pubg1 quest is DELETED (boss 2026-12-27).
        // Cancel its already-armed copies (v5.7.53 index 16, data
        // URIs solo://quest/pubg1/primary|backup) so the old 17:00
        // "PUBG Time - Part 1" can never ring next to English
        // Pronunciation & Speaking. FLAG_NO_CREATE; notifyQuest also
        // refuses unknown ids as a safety net.
        {
            Intent oldPubg = new Intent(context, QuestReceiver.class);
            oldPubg.setAction(ACTION_QUEST);
            oldPubg.setData(Uri.parse("solo://quest/pubg1/primary"));
            PendingIntent oldPubgPi = PendingIntent.getBroadcast(context, 116, oldPubg,
                    PendingIntent.FLAG_NO_CREATE | PendingIntent.FLAG_IMMUTABLE);
            if (oldPubgPi != null) { am.cancel(oldPubgPi); oldPubgPi.cancel(); }
            int[] stalePubgBackup = {BACKUP_CODE_BASE + 16, BACKUP2_CODE_BASE + 16, TWIN_CODE_BASE + 16};
            for (int code : stalePubgBackup) {
                Intent oldB = new Intent(context, QuestReceiver.class);
                oldB.setAction(ACTION_QUEST_BACKUP);
                oldB.setData(Uri.parse("solo://quest/pubg1/backup"));
                PendingIntent oldBPi = PendingIntent.getBroadcast(context, code, oldB,
                        PendingIntent.FLAG_NO_CREATE | PendingIntent.FLAG_IMMUTABLE);
                if (oldBPi != null) { am.cancel(oldBPi); oldBPi.cancel(); }
            }
        }
        // v5.7.55 (boss 2026-12-31): morning Quran/Study quests
        // DELETED (bandworkout/restquran/reststudy), replaced by
        // Saitama every day. Cancel their already-armed copies
        // (v5.7.54 indices 4/6/7, data URIs
        // solo://quest/<id>/primary|backup) so they can never ring.
        // FLAG_NO_CREATE; notifyQuest also refuses unknown ids.
        {
            String[][] removed = {{"bandworkout", "4"}, {"restquran", "6"}, {"reststudy", "7"}};
            for (String[] r : removed) {
                int idx = Integer.parseInt(r[1]);
                Intent oldQ = new Intent(context, QuestReceiver.class);
                oldQ.setAction(ACTION_QUEST);
                oldQ.setData(Uri.parse("solo://quest/" + r[0] + "/primary"));
                PendingIntent oldQPi = PendingIntent.getBroadcast(context, 100 + idx, oldQ,
                        PendingIntent.FLAG_NO_CREATE | PendingIntent.FLAG_IMMUTABLE);
                if (oldQPi != null) { am.cancel(oldQPi); oldQPi.cancel(); }
                int[] staleBackup = {BACKUP_CODE_BASE + idx, BACKUP2_CODE_BASE + idx, TWIN_CODE_BASE + idx};
                for (int code : staleBackup) {
                    Intent oldB = new Intent(context, QuestReceiver.class);
                    oldB.setAction(ACTION_QUEST_BACKUP);
                    oldB.setData(Uri.parse("solo://quest/" + r[0] + "/backup"));
                    PendingIntent oldBPi = PendingIntent.getBroadcast(context, code, oldB,
                            PendingIntent.FLAG_NO_CREATE | PendingIntent.FLAG_IMMUTABLE);
                    if (oldBPi != null) { am.cancel(oldBPi); oldBPi.cancel(); }
                }
            }
        }
        // v5.7.57 (boss 2027-01-02): Active Rest DELETED — Saturday
        // is prayers only, no sport. Cancel its already-armed copies
        // (index 5, data URIs solo://quest/activerest/primary|backup)
        // so it can never ring again. FLAG_NO_CREATE; the ring-path
        // day guard (isAllowedOn) also refuses it on every day.
        {
            Intent oldAr = new Intent(context, QuestReceiver.class);
            oldAr.setAction(ACTION_QUEST);
            oldAr.setData(Uri.parse("solo://quest/activerest/primary"));
            PendingIntent oldArPi = PendingIntent.getBroadcast(context, 105, oldAr,
                    PendingIntent.FLAG_NO_CREATE | PendingIntent.FLAG_IMMUTABLE);
            if (oldArPi != null) { am.cancel(oldArPi); oldArPi.cancel(); }
            int[] staleArBackup = {BACKUP_CODE_BASE + 5, BACKUP2_CODE_BASE + 5, TWIN_CODE_BASE + 5};
            for (int code : staleArBackup) {
                Intent oldB = new Intent(context, QuestReceiver.class);
                oldB.setAction(ACTION_QUEST_BACKUP);
                oldB.setData(Uri.parse("solo://quest/activerest/backup"));
                PendingIntent oldBPi = PendingIntent.getBroadcast(context, code, oldB,
                        PendingIntent.FLAG_NO_CREATE | PendingIntent.FLAG_IMMUTABLE);
                if (oldBPi != null) { am.cancel(oldBPi); oldBPi.cancel(); }
            }
        }
        // v5.7.16: NOW cancel stale codes only (100 + QUESTS.length ..
        // 131 — leftovers from longer lists, e.g. the v5.7.29-31
        // 23-quest codes 116-122). Codes 100..100+QUESTS.length-1
        // were just armed above and must NOT be touched. FLAG_NO_CREATE:
        // only existing ones are touched.
        for (int code = 100 + QUESTS.length; code < 100 + 32; code++) {
            Intent old = new Intent(context, QuestReceiver.class);
            old.setAction(ACTION_QUEST);
            PendingIntent oldPi = PendingIntent.getBroadcast(context, code, old,
                    PendingIntent.FLAG_NO_CREATE | PendingIntent.FLAG_IMMUTABLE);
            if (oldPi != null) {
                am.cancel(oldPi);
                oldPi.cancel();
            }
        }
        // v5.7.40: same stale sweep for backup codes, so a removed
        // quest's backup can never ring with an old title.
        // v5.7.41: sweep the +7 min second-backup codes too.
        for (int code = BACKUP_CODE_BASE + QUESTS.length; code < BACKUP_CODE_BASE + 32; code++) {
            Intent old = new Intent(context, QuestReceiver.class);
            old.setAction(ACTION_QUEST_BACKUP);
            PendingIntent oldPi = PendingIntent.getBroadcast(context, code, old,
                    PendingIntent.FLAG_NO_CREATE | PendingIntent.FLAG_IMMUTABLE);
            if (oldPi != null) {
                am.cancel(oldPi);
                oldPi.cancel();
            }
        }
        for (int code = BACKUP2_CODE_BASE + QUESTS.length; code < BACKUP2_CODE_BASE + 32; code++) {
            Intent old = new Intent(context, QuestReceiver.class);
            old.setAction(ACTION_QUEST_BACKUP);
            PendingIntent oldPi = PendingIntent.getBroadcast(context, code, old,
                    PendingIntent.FLAG_NO_CREATE | PendingIntent.FLAG_IMMUTABLE);
            if (oldPi != null) {
                am.cancel(oldPi);
                oldPi.cancel();
            }
        }
        // v5.7.42: same stale sweep for the exact-time twin codes.
        for (int code = TWIN_CODE_BASE + QUESTS.length; code < TWIN_CODE_BASE + 32; code++) {
            Intent old = new Intent(context, QuestReceiver.class);
            old.setAction(ACTION_QUEST_BACKUP);
            PendingIntent oldPi = PendingIntent.getBroadcast(context, code, old,
                    PendingIntent.FLAG_NO_CREATE | PendingIntent.FLAG_IMMUTABLE);
            if (oldPi != null) {
                am.cancel(oldPi);
                oldPi.cancel();
            }
        }
        // v5.6.4: always arm the watchdog with the quest alarms, so the
        // chain repairs itself without any app open.
        scheduleWatchdog(context);
    }

    // v5.7.20 (boss, 2026-11-11): launch the board DIRECTLY when a
    // quest alarm fires. A full-screen-intent notification only takes
    // over the screen when the device is LOCKED / screen off; when the
    // phone is UNLOCKED and in use it shows as a heads-up pill and the
    // board only opens if he taps it — that is why the Asr 15:35 alarm
    // showed only the "Asr Prayer + Quran" pill and the board never
    // popped up. The quest alarms are set with setAlarmClock, which
    // grants a temporary exemption from Android's background-activity-
    // launch restrictions when the alarm fires, so this direct launch
    // is allowed. The notification (with its full-screen intent) is
    // STILL posted as a fallback — if this launch is blocked, the user
    // taps the notification to open the board. Never throws: a failed
    // launch must not break the alarm (ding + loop + notification).
    // v5.7.21 CORRECTION (boss, 2026-11-11): he INSTALLED v5.7.20
    // and tested it (Alarm Test) — NO CHANGE, only the pill. The
    // setAlarmClock exemption did NOT let the startActivity through
    // on his phone (Android 16 / HiOS background-activity-launch
    // rules — the block is swallowed by the try/catch below, so the
    // alarm looks normal except the board never opens). The direct
    // launch now relies on SYSTEM_ALERT_WINDOW ("Display over other
    // apps"), granted once via the MainActivity prompt — that IS a
    // background-launch exemption. Until it is granted, this launch
    // keeps being blocked and the notification stays the only path.
    private static void launchBoardDirectly(Context context, String questId, String title) {
        try {
            Intent open = new Intent(context, QuestAlarmActivity.class);
            open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            open.putExtra("quest_id", questId);
            open.putExtra("quest_title", title);
            open.putExtra("quest_time", questTimeFor(questId));
            if (isGoalQuest(questId)) {
                open.putExtra("show_quest_info", true);
            }
            // v5.7.23: the goal test opens the board in TEST mode (a
            // preview — it writes no state).
            if ("goaltest".equals(questId)) {
                open.putExtra("goal_test", true);
            }
            // v5.7.25: the level-up test opens the level-up board in
            // TEST mode (sample deed, writes no state).
            if ("leveluptest".equals(questId)) {
                open.putExtra("board_mode", "levelup");
                open.putExtra("levelup_test", true);
                open.putExtra("deed", "You done your Goal");
            }
            context.startActivity(open);
        } catch (Exception ignored) {
            // Fallback: the notification (posted right after) opens the board on tap.
        }
    }

    // v5.7.44 (boss 2026-12-08: "3 alarms come at once — if the
    // original comes, all others cancel; if 1 backup comes, the
    // others cancel"): exactly ONE copy rings. The first delivery
    // to reach notifyQuest CLAIMS the ring synchronously (shown
    // stamp committed to disk before any sound starts); every
    // other copy in the same minute sees the claim and returns
    // without ringing. If the claiming attempt died silently
    // (no loop playing, no notification on screen), a later copy
    // re-claims and rings — recovery, not duplication. Test
    // alarms always ring. Returns true when this call rang.
    public static boolean notifyQuest(Context context, String tag, String title) {
        return notifyQuest(context, tag, title, 0);
    }

    // v5.7.45: the single gate EVERY real quest ring passes through
    // (primary, twin, both backups, late deliveries). Inside one
    // synchronized block it checks decided + claim + dismissed +
    // freshness, then commits the quest+date claim to disk BEFORE
    // any sound or banner. Exactly one copy per quest per day can
    // ever ring; a decided quest can never ring again that day,
    // however late or stale the delivery is. Test alarms exempt.
    public static boolean notifyQuest(Context context, String tag, String title,
                                      long scheduledFor) {
        ensureChannel(context);
        NotificationManager nm =
                (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return false;
        boolean isTest = "alarmtest".equals(tag) || "goaltest".equals(tag)
                || "leveluptest".equals(tag);
        // v5.7.46: a stale alarm for a DELETED quest (e.g. breakfast,
        // replaced by restshower Sun-Fri) must never ring — unknown
        // ids are refused outright instead of skipping the gate below.
        if (!isTest && !isQuestId(tag)) return false;
        if (!isTest && isQuestId(tag)) {
            synchronized (CLAIM_LOCK) {
                long now = System.currentTimeMillis();
                if (wasDecidedToday(context, tag)) return false;
                if (hasClaimToday(context, tag)) return false;
                if (wasDismissedToday(context, tag)) return false;
                if (scheduledFor > 0) {
                    // Identity guard (boss 2026-12-13: workout/run
                    // cross-wiring): the occurrence must be THIS
                    // quest's own minute — a run copy stamped 05:30
                    // or a workout copy stamped 06:00 never rings.
                    Calendar occ = Calendar.getInstance();
                    occ.setTimeInMillis(scheduledFor);
                    String occTime = String.format(Locale.US, "%02d:%02d",
                            occ.get(Calendar.HOUR_OF_DAY), occ.get(Calendar.MINUTE));
                    if (!occTime.equals(questTimeFor(tag))) return false;
                    // v5.7.48: day guard — a stale alarm armed under
                    // the old routine (e.g. Tue/Thu workout/run) must
                    // never ring on a day the quest no longer runs.
                    if (!isAllowedOn(occ, tag)) return false;
                    // Stale occurrence (another day) or a future
                    // occurrence delivered early: never ring it.
                    if (!isSameDay(scheduledFor, now)) return false;
                    if (scheduledFor - now > FRESHNESS_MS) return false;
                    // Freshness guard: >2 min late for an already
                    // handled quest stays silent (the checks above
                    // already cover it; kept explicit for clarity).
                    if (now - scheduledFor > FRESHNESS_MS
                            && (wasDecidedToday(context, tag)
                                || hasClaimToday(context, tag)
                                || wasDismissedToday(context, tag))) {
                        return false;
                    }
                }
                try {
                    SharedPreferences prefs =
                            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
                    boolean committed = prefs.edit()
                            .putLong(claimKey(tag), now)
                            .putLong(KEY_SHOWN_PREFIX + tag, now)
                            .commit();
                    if (!committed) return false;
                } catch (Exception e) {
                    return false;
                }
            }
        }
        // A fresh alarm delivery: not dismissed, loop not started yet.
        alarmDismissed = false;
        // v5.7.41: remember WHICH quest is ringing so an explicit
        // dismissal (tap / swipe / ACCEPT / DECLINE) can be stamped
        // against it — the backup trusts that stamp, not the
        // notification's presence.
        try {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit().putString(KEY_RINGING_QUEST, tag).apply();
        } catch (Exception ignored) {}
        // v5.7.41: a ring at zero alarm volume is a silent skip —
        // raise the alarm stream to an audible level first (a real
        // clock alarm is never mute).
        ensureAudibleAlarmVolume(context);
        // v5.7.20: pop the board up immediately, even when the phone is
        // unlocked — the notification below is the fallback.
        launchBoardDirectly(context, tag, title);
        nm.notify(tag, 1, buildQuestNotification(context, tag, title, SILENT_CHANNEL_ID));
        // v5.7.12: the Solo Leveling System ding, once, when the alarm
        // fires — in ADDITION to the WAKEY loop (which keeps ringing
        // until dismissed). Bundled offline in assets/system-ding.mp3.
        playSystemDing(context);
        // v4.6: loop starts IMMEDIATELY — the notification above is
        // silent, so the looping MediaPlayer is the only sound (boss,
        // 2026-11-07: the 46s WAKEY sound must keep repeating until he
        // dismisses the alarm, like a normal clock alarm).
        // v4.7: hold a WakeLock while the loop starts — without it the
        // system can kill the app process right after onReceive returns,
        // before prepareAsync finishes, and the alarm is completely
        // silent (that is how the 06:30 alarm was "delivered" 17 min
        // late on 2026-11-08: it posted silently and he only saw it
        // when he opened the app at 06:47). The lock releases as soon
        // as the loop is playing (or the fallback fires), 60s max.
        acquireAlarmWakeLock(context);
        startAlarmLoop(context, tag, title);
        return true;
    }

    // v5.7.29: quests that open the GOAL notification — the two real
    // goal quests (Morning Workout 05:30, Outdoor Running 06:00) plus
    // the 1-minute goal test ("goaltest"), which is a preview of the
    // same board.
    private static boolean isGoalQuest(String questId) {
        // v5.7.48: workout is Dips/Pull-Ups/Six Pack now, not the
        // push/sit/squat goal board — only the run opens it.
        return "run".equals(questId)
                || "goaltest".equals(questId);
    }

    // v5.7.12: the quest's HH:MM for the full-screen System window.
    // "alarmtest" has no entry — the window shows no time line.
    private static String questTimeFor(String questId) {
        if (questId == null) return "";
        for (String[] q : QUESTS) {
            if (questId.equals(q[0])) return q[1];
        }
        return "";
    }

    // One builder for the quest alarm notification, on any channel —
    // the silent channel (loop is the sound) or the sounding channel
    // (fallback: the channel sound plays once).
    private static Notification buildQuestNotification(Context context, String questId, String title, String channelId) {
        // v5.7.12: a quest alarm opens the full-screen System window
        // (QuestAlarmActivity) — the anime's blue NOTIFICATION panel
        // with ACCEPT / DECLINE below — instead of MainActivity.
        // Request codes 5/6: scheduleAll's showApp intents use 0 and
        // the notification tap uses 1, so nothing can clobber this
        // via FLAG_UPDATE_CURRENT. The loop keeps ringing (no stop
        // extra) until ACCEPT/DECLINE or a notification tap/swipe.
        boolean goal = isGoalQuest(questId); // v5.7.29: goal quests open the 4-goal board
        Intent open = new Intent(context, QuestAlarmActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        open.setData(Uri.parse("solo://quest/" + questId + "/board"));
        open.putExtra("quest_id", questId);
        open.putExtra("quest_title", title);
        open.putExtra("quest_time", questTimeFor(questId));
        if (goal) open.putExtra("show_quest_info", true);
        // v5.7.23: the goal test opens the board in TEST mode (preview).
        if ("goaltest".equals(questId)) open.putExtra("goal_test", true);
        // v5.7.25: the level-up test opens the level-up board in TEST mode.
        if ("leveluptest".equals(questId)) {
            open.putExtra("board_mode", "levelup");
            open.putExtra("levelup_test", true);
            open.putExtra("deed", "You done your Goal");
        }
        // v5.7.45: per-quest request codes. PendingIntent identity
        // ignores extras, so the old shared codes (5/6, 1, 2) let
        // one quest's notification overwrite another's intent —
        // a workout notification could open the run board.
        int qIdx = questIndex(questId);
        PendingIntent fullScreen = PendingIntent.getActivity(context, 500 + qIdx, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        // Tapping the notification dismisses the alarm: same screen, but
        // with an extra so MainActivity stops the looping sound.
        Intent tap = new Intent(context, MainActivity.class);
        tap.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        tap.setData(Uri.parse("solo://quest/" + questId + "/tap"));
        tap.putExtra("stop_alarm_loop", true);
        tap.putExtra("stop_quest_id", questId);
        if (goal) tap.putExtra("show_quest_info", true);
        PendingIntent tapPending = PendingIntent.getActivity(context, 600 + qIdx, tap,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        // Swiping the notification away also dismisses the alarm.
        Intent stop = new Intent(context, QuestReceiver.class);
        stop.setAction(ACTION_STOP_ALARM);
        stop.setData(Uri.parse("solo://quest/" + questId + "/stop"));
        stop.putExtra("quest_id", questId);
        PendingIntent deletePending = PendingIntent.getBroadcast(context, 700 + qIdx, stop,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            b = new Notification.Builder(context, channelId);
        } else {
            b = new Notification.Builder(context);
        }
        b.setContentTitle("⚔️ Quest time is here")
                .setContentText(title)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentIntent(tapPending)
                .setCategory(Notification.CATEGORY_ALARM)
                .setVibrate(new long[]{0, 1000, 500, 1000, 500, 1000})
                .setPriority(Notification.PRIORITY_HIGH)
                .setFullScreenIntent(fullScreen, true)
                .setDeleteIntent(deletePending)
                .setAutoCancel(true);
        return b.build();
    }

    // Looping alarm sound (boss, 2026-11-07): Android plays a
    // notification channel sound ONCE and never loops it, so the loop
    // IS the sound — a looping MediaPlayer playing the chosen sound
    // (WAKEY, ~46s) until the alarm is dismissed (tap the notification,
    // swipe it away, or ACCEPT/DECLINE a quest in the app).
    // v4.6: the loop starts IMMEDIATELY when the alarm fires. v4.5
    // waited ~46s for the channel sound to finish first (delayed
    // Handler callback) — on his phone the process was gone by then,
    // so the sound played once and stopped. No delay now: the
    // notification is silent (silent channel) and the player starts
    // right away, so there is no doubling and no window to miss.
    private static MediaPlayer loopPlayer;
    // v4.7: set true the moment the loop is actually playing; the
    // fallback (below) only fires when this is still false, so the
    // alarm can never be silent AND never doubles when the loop works.
    private static boolean loopStarted = false;
    private static boolean fallbackPosted = false;
    // Set when the user dismisses the alarm (tap / swipe / ACCEPT /
    // DECLINE) so the fallback never rings after a dismissal.
    private static boolean alarmDismissed = false;
    private static PowerManager.WakeLock alarmWakeLock;

    private static void acquireAlarmWakeLock(Context context) {
        try {
            if (alarmWakeLock == null) {
                PowerManager pm = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
                if (pm == null) return;
                alarmWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SoloLeveling:alarm");
                alarmWakeLock.setReferenceCounted(false);
            }
            if (!alarmWakeLock.isHeld()) alarmWakeLock.acquire(60_000);
        } catch (Exception ignored) {}
    }

    private static void releaseAlarmWakeLock() {
        try {
            if (alarmWakeLock != null && alarmWakeLock.isHeld()) alarmWakeLock.release();
        } catch (Exception ignored) {}
    }

    // Fallback (v4.7): the loop did not start — ring the alarm once
    // from the sounding channel (the saved WAKEY sound) so the alarm
    // is never silent. The silent notification is cancelled first and
    // re-posted on the sounding channel (same tag/id, so no duplicate);
    // a fresh post plays the channel sound. Only fires when the loop
    // is not playing, so it never doubles with the loop.
    private static void postFallbackAlarm(final Context context, final String tag, final String title) {
        try {
            NotificationManager nm =
                    (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            nm.cancel(tag, 1);
            nm.notify(tag, 1, buildQuestNotification(context, tag, title, currentChannelId(context)));
            // v5.7.40: the fallback rang — stamp it so the +2 min
            // backup stays silent.
            stampAlarmShown(context, tag);
        } catch (Exception ignored) {}
    }

    // v5.7.40: record that this quest's alarm actually rang (loop
    // playing or fallback posted), so the +2 min backup can tell a
    // rung alarm from a lost one.
    private static void stampAlarmShown(Context context, String questId) {
        if (questId == null) return;
        try {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit().putLong(KEY_SHOWN_PREFIX + questId, System.currentTimeMillis()).apply();
        } catch (Exception ignored) {}
    }

    private static boolean wasShownRecently(Context context, String questId) {
        if (questId == null) return false;
        try {
            long ms = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .getLong(KEY_SHOWN_PREFIX + questId, 0);
            return ms > 0 && System.currentTimeMillis() - ms < 10 * 60 * 1000;
        } catch (Exception e) {
            return false;
        }
    }

    // v5.7.41: true only when the loop is audibly playing right now
    // (the old loopStarted flag stayed true after a stop, which
    // could silence a backup even when nothing was sounding).
    // v5.7.45: true only while THIS quest's loop is audibly
    // playing — MainActivity banners nothing else (no stale
    // workout banner while the run alarm rings, or after stop).
    public static boolean isCurrentlyRinging(Context context, String questId) {
        if (context == null || questId == null || !isLoopPlaying()) return false;
        try {
            String ringing = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .getString(KEY_RINGING_QUEST, null);
            return questId.equals(ringing);
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean isLoopPlaying() {
        try {
            return loopPlayer != null && loopPlayer.isPlaying();
        } catch (Exception e) {
            return false;
        }
    }

    // v5.7.41: stamp an EXPLICIT dismissal (tap / swipe / ACCEPT /
    // DECLINE) against the quest that is ringing. This stamp — not
    // the notification vanishing — is what silences the backups.
    private static void stampAlarmDismissed(Context context) {
        stampAlarmDismissed(context, null);
    }

    // v5.7.45: dismissal is committed synchronously and also claims
    // the quest for today, so no later copy can re-ring after he
    // stopped it. The quest id comes from the dismissing intent
    // when known (notification swipe/tap, board), else the ringing
    // quest. A dismissal never claims a quest whose time has not
    // come yet today (a stale stop must not silence a future alarm).
    private static void stampAlarmDismissed(Context context, String questId) {
        if (context == null) return;
        try {
            SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            String qid = questId != null ? questId
                    : prefs.getString(KEY_RINGING_QUEST, null);
            if (qid == null) return;
            long now = System.currentTimeMillis();
            SharedPreferences.Editor ed =
                    prefs.edit().putLong(KEY_DISMISSED_PREFIX + qid, now);
            if (isQuestId(qid) && !hasClaimToday(context, qid)
                    && questTimeTodayMs(qid) <= now + FRESHNESS_MS) {
                ed.putLong(claimKey(qid), now);
            }
            ed.commit();
        } catch (Exception ignored) {}
    }

    // v5.7.45 helpers: date-keyed claim + same-day checks.
    private static String claimKey(String questId) {
        return KEY_CLAIM_PREFIX + todayKey() + "_" + questId;
    }

    public static boolean hasClaimToday(Context context, String questId) {
        if (context == null || questId == null) return false;
        try {
            return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .getLong(claimKey(questId), 0) > 0;
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean isSameDay(long a, long b) {
        Calendar ca = Calendar.getInstance(); ca.setTimeInMillis(a);
        Calendar cb = Calendar.getInstance(); cb.setTimeInMillis(b);
        return ca.get(Calendar.YEAR) == cb.get(Calendar.YEAR)
                && ca.get(Calendar.DAY_OF_YEAR) == cb.get(Calendar.DAY_OF_YEAR);
    }

    public static boolean wasDismissedToday(Context context, String questId) {
        if (context == null || questId == null) return false;
        try {
            long dismissed = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .getLong(KEY_DISMISSED_PREFIX + questId, 0);
            return dismissed > 0 && isSameDay(dismissed, System.currentTimeMillis());
        } catch (Exception e) {
            return false;
        }
    }

    private static int questIndex(String questId) {
        if (questId != null) {
            for (int i = 0; i < QUESTS.length; i++) {
                if (questId.equals(QUESTS[i][0])) return i;
            }
        }
        return 31; // test/unknown ids share one slot, as before
    }

    private static long questTimeTodayMs(String questId) {
        String t = questTimeFor(questId);
        if (t == null || t.length() < 5) return Long.MAX_VALUE;
        try {
            Calendar cal = Calendar.getInstance();
            cal.set(Calendar.HOUR_OF_DAY, Integer.parseInt(t.substring(0, 2)));
            cal.set(Calendar.MINUTE, Integer.parseInt(t.substring(3, 5)));
            cal.set(Calendar.SECOND, 0);
            cal.set(Calendar.MILLISECOND, 0);
            return cal.getTimeInMillis();
        } catch (Exception e) {
            return Long.MAX_VALUE;
        }
    }

    // v5.7.41: the backup stays silent only when he explicitly
    // dismissed THIS ring (dismissal stamp at or after the ring
    // stamp, within the last 15 minutes).
    private static boolean wasDismissedAfterShown(Context context, String questId) {
        if (questId == null) return false;
        try {
            SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            long dismissed = prefs.getLong(KEY_DISMISSED_PREFIX + questId, 0);
            if (dismissed <= 0) return false;
            long shown = prefs.getLong(KEY_SHOWN_PREFIX + questId, 0);
            // v5.7.45: no 15-minute expiry — a dismissal today
            // silences this quest's copies for the whole day.
            return dismissed >= shown
                    && isSameDay(dismissed, System.currentTimeMillis());
        } catch (Exception e) {
            return false;
        }
    }

    // v5.7.42: true when this quest's alarm ring started within
    // the last 90 seconds (the shown stamp is written when the
    // ring starts). Silences the exact-time twin when the primary
    // already rang in the same minute.
    private static boolean ringStartedRecently(Context context, String questId) {
        if (questId == null) return false;
        try {
            SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            long shown = prefs.getLong(KEY_SHOWN_PREFIX + questId, 0);
            return shown > 0 && System.currentTimeMillis() - shown < 90 * 1000;
        } catch (Exception e) {
            return false;
        }
    }

    // v5.7.41: if the alarm stream is muted, raise it so the ring
    // is audible. Never lowers a volume he set himself.
    private static void ensureAudibleAlarmVolume(Context context) {
        try {
            android.media.AudioManager am = (android.media.AudioManager)
                    context.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return;
            int max = am.getStreamMaxVolume(android.media.AudioManager.STREAM_ALARM);
            int cur = am.getStreamVolume(android.media.AudioManager.STREAM_ALARM);
            int floor = Math.max(1, (int) Math.round(max * 0.6));
            if (cur < floor) {
                am.setStreamVolume(android.media.AudioManager.STREAM_ALARM, floor, 0);
            }
        } catch (Exception ignored) {}
    }

    // v5.7.40: is this quest's alarm notification still on screen?
    // (Posted with tag=questId, id=1.) Gone = he dismissed it.
    private static boolean alarmNotificationActive(Context context, String questId) {
        if (questId == null) return false;
        try {
            NotificationManager nm =
                    (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return false;
            for (android.service.notification.StatusBarNotification sbn : nm.getActiveNotifications()) {
                if (sbn.getId() == 1 && questId.equals(sbn.getTag())) return true;
            }
        } catch (Exception ignored) {}
        return false;
    }

    // v5.7.12: one-shot System ding (assets/system-ding.mp3 — the real
    // Solo Leveling System notification sound, bundled offline). Never
    // throws: a missing asset must not break the alarm.
    private static void playSystemDing(Context context) {
        try {
            android.content.res.AssetFileDescriptor afd =
                    context.getAssets().openFd("system-ding.mp3");
            final MediaPlayer mp = new MediaPlayer();
            mp.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build());
            mp.setDataSource(afd.getFileDescriptor(), afd.getStartOffset(), afd.getLength());
            try { afd.close(); } catch (Exception ignored) {}
            mp.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                @Override public void onCompletion(MediaPlayer p) {
                    try { p.release(); } catch (Exception ignored) {}
                }
            });
            mp.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                @Override public boolean onError(MediaPlayer p, int what, int extra) {
                    try { p.release(); } catch (Exception ignored) {}
                    return true;
                }
            });
            mp.prepare();
            mp.start();
        } catch (Exception ignored) {}
    }

    public static void startAlarmLoop(final Context context, final String tag, final String title) {
        stopAlarmLoop();
        loopStarted = false;
        fallbackPosted = false;
        final Handler handler = new Handler(Looper.getMainLooper());
        final Runnable fallbackCheck = new Runnable() {
            @Override public void run() {
                if (loopStarted || fallbackPosted || alarmDismissed) {
                    releaseAlarmWakeLock();
                    return;
                }
                fallbackPosted = true;
                postFallbackAlarm(context, tag, title);
                releaseAlarmWakeLock();
            }
        };
        // If the loop is not playing 5s after the alarm fired, ring once
        // from the channel instead of staying silent.
        handler.postDelayed(fallbackCheck, 5000);
        final Uri sound = alarmSound(context);
        try {
            final MediaPlayer mp = new MediaPlayer();
            mp.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build());
            mp.setDataSource(context.getApplicationContext(), sound);
            mp.setLooping(true);
            mp.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
                @Override public void onPrepared(MediaPlayer p) {
                    // Stopped before it was ready: do not start.
                    if (loopPlayer != p) { releaseAlarmWakeLock(); return; }
                    try {
                        p.start();
                        loopStarted = true;
                        // v5.7.40: the loop is ringing — stamp it so
                        // the +2 min backup stays silent.
                        stampAlarmShown(context, tag);
                    } catch (Exception ignored) {}
                    releaseAlarmWakeLock();
                }
            });
            mp.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                @Override public boolean onError(MediaPlayer p, int what, int extra) {
                    try { p.release(); } catch (Exception ignored) {}
                    if (loopPlayer == p) loopPlayer = null;
                    releaseAlarmWakeLock();
                    handler.post(fallbackCheck);
                    return true;
                }
            });
            loopPlayer = mp;
            mp.prepareAsync();
        } catch (Exception ignored) {
            // prepareAsync never started — the delayed check fires the fallback.
        }
    }

    public static void stopAlarmLoop() {
        MediaPlayer mp = loopPlayer;
        loopPlayer = null;
        // v5.7.41: reset the flag with the player — a stale "started"
        // must never make a backup think sound is playing.
        loopStarted = false;
        if (mp != null) {
            try { if (mp.isPlaying()) mp.stop(); } catch (Exception ignored) {}
            try { mp.release(); } catch (Exception ignored) {}
        }
    }

    // The user dismissed the alarm (tap the notification, swipe it away,
    // or ACCEPT/DECLINE a quest): stop the sound and make sure the
    // fallback never rings afterwards.
    // v5.7.41: stamp the explicit dismissal so the +2/+7 min backups
    // stay silent for the right reason (he handled it), while a
    // notification that merely vanished no longer silences them.
    public static void dismissAlarm(Context context) {
        dismissAlarm(context, null);
    }

    public static void dismissAlarm(Context context, String questId) {
        alarmDismissed = true;
        stampAlarmDismissed(context, questId);
        stopAlarmLoop();
        releaseAlarmWakeLock();
    }

    // The user's chosen alarm sound (picked in the app's Notifications
    // section via the system ringtone picker, boss 2026-11-07), or the
    // system default alarm when nothing is chosen yet. Stored in
    // SharedPreferences so the receiver (which runs without the UI)
    // can read it when an alarm fires.
    private static final String PREFS = "solo_leveling_prefs";
    private static final String KEY_SOUND = "alarm_sound_uri";

    // v5.7.36 (boss, 2026-11-24): last re-arm timestamp — recorded in
    // SharedPreferences on every scheduleAll() call (app open, boot,
    // update, watchdog, WorkManager tick, alarm delivery), so the §6
    // "Alarms armed" line can show WHEN the chain was last armed and a
    // future miss is diagnosable from a screenshot.
    private static final String KEY_LAST_REARM = "last_alarm_rearm_ms";

    // v5.7.30 (boss, 2026-11-20): today's decided items — recorded
    // in SharedPreferences when an ACCEPT/DECLINE lands (MainActivity
    // bridge, from the web app's decideQuest), so the receiver can
    // skip the alarm for an item he already handled himself before
    // its alarm time. One JSON object {"date":"yyyy-MM-dd",
    // "ids":[...]}, same shape as the goal board's pending state.
    // Date-keyed, so tomorrow starts fresh with no reset needed.
    private static final String KEY_DECISIONS = "quest_decisions_v1";

    private static String todayKey() {
        try {
            return new java.text.SimpleDateFormat("yyyy-MM-dd",
                    java.util.Locale.US).format(new java.util.Date());
        } catch (Exception e) {
            return "";
        }
    }

    /** True when this id is one of the 17 alarm quests (the only ids
     * that can be recorded as decided — test ids, stop alarms and
     * message boards never are, so they always ring). */
    public static boolean isQuestId(String id) {
        if (id == null) return false;
        for (String[] q : QUESTS) {
            if (id.equals(q[0])) return true;
        }
        return false;
    }

    /** Record that this quest was ACCEPTED or DECLINED today (either
     * counts — the item is handled, so its alarm must not ring).
     * Deduped; a second call for the same quest today is a no-op. */
    public static void recordQuestDecision(Context context, String questId) {
        if (context == null || !isQuestId(questId)) return;
        try {
            SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            String today = todayKey();
            String raw = prefs.getString(KEY_DECISIONS, null);
            org.json.JSONObject obj;
            org.json.JSONArray arr;
            if (raw != null) {
                obj = new org.json.JSONObject(raw);
                if (!today.equals(obj.optString("date", ""))) {
                    obj = new org.json.JSONObject();
                    obj.put("date", today);
                    arr = new org.json.JSONArray();
                } else {
                    arr = obj.optJSONArray("ids");
                    if (arr == null) arr = new org.json.JSONArray();
                }
            } else {
                obj = new org.json.JSONObject();
                obj.put("date", today);
                arr = new org.json.JSONArray();
            }
            boolean present = false;
            for (int i = 0; i < arr.length(); i++) {
                if (questId.equals(arr.optString(i))) present = true;
            }
            if (!present) arr.put(questId);
            obj.put("ids", arr);
            // v5.7.45: commit (not apply) so the decision survives a
            // process kill, and claim the quest for today in the
            // same write — a decided quest can never ring again
            // today, even if a stale copy is delivered later.
            SharedPreferences.Editor ed = prefs.edit()
                    .putString(KEY_DECISIONS, obj.toString());
            if (prefs.getLong(claimKey(questId), 0) <= 0) {
                ed.putLong(claimKey(questId), System.currentTimeMillis());
            }
            ed.commit();
        } catch (Exception ignored) {}
    }

    /** True when this quest was already ACCEPTED or DECLINED today —
     * its alarm must not ring (v5.7.30). */
    public static boolean wasDecidedToday(Context context, String questId) {
        if (context == null || questId == null) return false;
        try {
            SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            String raw = prefs.getString(KEY_DECISIONS, null);
            if (raw != null) {
                org.json.JSONObject obj = new org.json.JSONObject(raw);
                if (todayKey().equals(obj.optString("date", ""))) {
                    org.json.JSONArray arr = obj.optJSONArray("ids");
                    if (arr != null) {
                        for (int i = 0; i < arr.length(); i++) {
                            if (questId.equals(arr.optString(i))) return true;
                        }
                    }
                }
            }
            // v5.7.45: a goal quest completed on the goal board is
            // decided the moment it is recorded as pending — the
            // receiver must not ring it again while MainActivity
            // has not consumed the pending decision yet.
            String pending = prefs.getString("goal_pending_decisions", null);
            if (pending != null) {
                org.json.JSONObject po = new org.json.JSONObject(pending);
                if (todayKey().equals(po.optString("date", ""))) {
                    org.json.JSONArray pa = po.optJSONArray("quests");
                    if (pa != null) {
                        for (int i = 0; i < pa.length(); i++) {
                            if (questId.equals(pa.optString(i))) return true;
                        }
                    }
                }
            }
        } catch (Exception ignored) {}
        return false;
    }

    /** Cancel this quest's pending alarm right now (belt-and-braces
     * for the fire-time check above — scheduleAll re-arms on every
     * app open / watchdog tick, so the cancel alone could never be
     * trusted, but it shrinks the window where the alarm is armed
     * after a decision). Finds the quest's code (100 + index in
     * QUESTS) and cancels only if it exists (FLAG_NO_CREATE). */
    public static void cancelQuestAlarm(Context context, String questId) {
        if (context == null || !isQuestId(questId)) return;
        try {
            AlarmManager am = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;
            int idx = -1;
            for (int i = 0; i < QUESTS.length; i++) {
                if (questId.equals(QUESTS[i][0])) { idx = i; break; }
            }
            if (idx < 0) return;
            Intent intent = new Intent(context, QuestReceiver.class);
            intent.setAction(ACTION_QUEST);
            intent.setData(Uri.parse("solo://quest/" + questId + "/primary"));
            PendingIntent pi = PendingIntent.getBroadcast(context, 100 + idx, intent,
                    PendingIntent.FLAG_NO_CREATE | PendingIntent.FLAG_IMMUTABLE);
            if (pi != null) {
                am.cancel(pi);
                pi.cancel();
            }
            // v5.7.40: cancel the backup too (the backup also checks
            // wasDecidedToday, but cancelling shrinks the window).
            Intent backup = new Intent(context, QuestReceiver.class);
            backup.setAction(ACTION_QUEST_BACKUP);
            backup.setData(Uri.parse("solo://quest/" + questId + "/backup"));
            PendingIntent backupPi = PendingIntent.getBroadcast(context, BACKUP_CODE_BASE + idx, backup,
                    PendingIntent.FLAG_NO_CREATE | PendingIntent.FLAG_IMMUTABLE);
            if (backupPi != null) {
                am.cancel(backupPi);
                backupPi.cancel();
            }
            // v5.7.42: cancel the +7 min backup and the exact-time
            // twin too.
            PendingIntent backup2Pi = PendingIntent.getBroadcast(context, BACKUP2_CODE_BASE + idx, backup,
                    PendingIntent.FLAG_NO_CREATE | PendingIntent.FLAG_IMMUTABLE);
            if (backup2Pi != null) {
                am.cancel(backup2Pi);
                backup2Pi.cancel();
            }
            PendingIntent twinPi = PendingIntent.getBroadcast(context, TWIN_CODE_BASE + idx, backup,
                    PendingIntent.FLAG_NO_CREATE | PendingIntent.FLAG_IMMUTABLE);
            if (twinPi != null) {
                am.cancel(twinPi);
                twinPi.cancel();
            }
        } catch (Exception ignored) {}
    }

    public static Uri alarmSound(Context context) {
        try {
            SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            String saved = prefs.getString(KEY_SOUND, null);
            if (saved != null && !saved.isEmpty()) {
                Uri u = Uri.parse(saved);
                if (u != null) return u;
            }
        } catch (Exception ignored) {}
        Uri u = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM);
        return u != null ? u : RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION);
    }

    // Display name of the current alarm sound (shown in the app).
    public static String alarmSoundName(Context context) {
        try {
            android.media.Ringtone r = RingtoneManager.getRingtone(context, alarmSound(context));
            if (r != null) {
                String t = r.getTitle(context);
                if (t != null && !t.isEmpty()) return t;
            }
        } catch (Exception ignored) {}
        return "Default alarm";
    }

    // v5.7.36: §6 "Alarms armed" diagnostic line — the next quest alarm
    // after now (same day-rules + roll-forward as scheduleAll) and the
    // last time the chain was re-armed, so a future miss is diagnosable
    // from a screenshot ("Alarms armed ✓ · next alarm 1:35 PM ·
    // re-armed 6:42 PM"). Times are 12-hour, like the rest of the app.
    private static String fmt12Label(Calendar c) {
        int h = c.get(Calendar.HOUR_OF_DAY);
        int m = c.get(Calendar.MINUTE);
        String ampm = h >= 12 ? "PM" : "AM";
        int h12 = h % 12;
        if (h12 == 0) h12 = 12;
        return h12 + ":" + (m < 10 ? "0" + m : "" + m) + " " + ampm;
    }

    /** The next quest alarm after now, as "1:35 PM" — same day-rules
     * and roll-forward as scheduleAll, so it always names a real
     * armed alarm (today, else the next allowed day). */
    public static String nextAlarmLabel() {
        long best = Long.MAX_VALUE;
        for (String[] q : QUESTS) {
            if ("activerest".equals(q[0])) continue; // v5.7.57: removed, never armed
            int hour = Integer.parseInt(q[1].substring(0, 2));
            int minute = Integer.parseInt(q[1].substring(3, 5));
            Calendar cal = Calendar.getInstance();
            while (!isAllowedOn(cal, q[0])) {
                cal.add(Calendar.DAY_OF_YEAR, 1);
            }
            cal.set(Calendar.HOUR_OF_DAY, hour);
            cal.set(Calendar.MINUTE, minute);
            cal.set(Calendar.SECOND, 0);
            cal.set(Calendar.MILLISECOND, 0);
            if (cal.getTimeInMillis() <= System.currentTimeMillis()) {
                do {
                    cal.add(Calendar.DAY_OF_YEAR, 1);
                } while (!isAllowedOn(cal, q[0]));
            }
            if (cal.getTimeInMillis() < best) best = cal.getTimeInMillis();
        }
        if (best == Long.MAX_VALUE) return "";
        Calendar c = Calendar.getInstance();
        c.setTimeInMillis(best);
        return fmt12Label(c);
    }

    /** When the alarm chain was last re-armed, as "6:42 PM" — or
     * "never" when scheduleAll has never run on this install. */
    public static String lastRearmLabel(Context context) {
        try {
            long ms = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .getLong(KEY_LAST_REARM, 0);
            if (ms <= 0) return "never";
            Calendar c = Calendar.getInstance();
            c.setTimeInMillis(ms);
            return fmt12Label(c);
        } catch (Exception e) {
            return "never";
        }
    }

    /** v5.7.41: when a quest alarm last actually rang, as
     * "6:45 AM" — the newest ring stamp across all quests. A §6
     * screenshot after a reported miss now shows whether the ring
     * happened at all. */
    public static String lastRingLabel(Context context) {
        try {
            SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            long best = 0;
            for (String[] q : QUESTS) {
                long ms = prefs.getLong(KEY_SHOWN_PREFIX + q[0], 0);
                if (ms > best) best = ms;
            }
            if (best <= 0) return "none yet";
            Calendar c = Calendar.getInstance();
            c.setTimeInMillis(best);
            return fmt12Label(c);
        } catch (Exception e) {
            return "none yet";
        }
    }

    /** One line for the §6 alarm box: "Alarms armed ✓ · next alarm
     * 1:35 PM · re-armed 6:42 PM · last ring 6:45 AM · backup on". */
    public static String alarmStatusLine(Context context) {
        return "Alarms armed ✓ · next alarm " + nextAlarmLabel()
                + " · re-armed " + lastRearmLabel(context)
                + " · last ring " + lastRingLabel(context) + " · backup on";
    }

    // Save the picked sound and rebuild the channel with it — a
    // channel's sound can't change after creation, and recreating with
    // the same ID restores the old sound (Android), so every sound
    // change moves to a NEW channel ID.
    public static void setAlarmSound(Context context, String uriString) {
        String oldId = currentChannelId(context);
        try {
            SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            int v = prefs.getInt(KEY_CHANNEL_VER, 0);
            prefs.edit().putString(KEY_SOUND, uriString == null ? "" : uriString)
                    .putInt(KEY_CHANNEL_VER, v + 1).apply();
        } catch (Exception ignored) {}
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm =
                    (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.deleteNotificationChannel(oldId);
        }
        ensureChannel(context);
    }

    public static void ensureChannel(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationManager nm =
                (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        // Drop the old silent v2.2 channel so only the alarm channel remains.
        nm.deleteNotificationChannel(OLD_CHANNEL_ID);
        // v4.0 migration: a custom sound saved under the original channel
        // ID never actually played (Android restores the old sound when a
        // channel is recreated with the same ID). Move to a new channel ID
        // once so the saved sound takes effect.
        try {
            SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            String saved = prefs.getString(KEY_SOUND, null);
            int v = prefs.getInt(KEY_CHANNEL_VER, 0);
            if (v == 0 && saved != null && !saved.isEmpty()) {
                nm.deleteNotificationChannel(CHANNEL_ID);
                prefs.edit().putInt(KEY_CHANNEL_VER, 1).apply();
            }
        } catch (Exception ignored) {}
        NotificationChannel ch = new NotificationChannel(
                currentChannelId(context), "Solo Leveling Alarms", NotificationManager.IMPORTANCE_HIGH);
        ch.setDescription("Quest alarms — ring like a clock alarm");
        ch.setSound(alarmSound(context), new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build());
        ch.enableVibration(true);
        ch.setVibrationPattern(new long[]{0, 1000, 500, 1000, 500, 1000});
        nm.createNotificationChannel(ch);
        // v4.6: silent channel for the alarm notifications themselves —
        // the looping MediaPlayer is the only sound, so this channel has
        // none. HIGH importance + vibration so it still shows and rings
        // visibly like a clock alarm.
        NotificationChannel silent = new NotificationChannel(
                SILENT_CHANNEL_ID, "Solo Leveling Alarms", NotificationManager.IMPORTANCE_HIGH);
        silent.setDescription("Quest alarms — sound loops from the app");
        silent.setSound(null, null);
        silent.enableVibration(true);
        silent.setVibrationPattern(new long[]{0, 1000, 500, 1000, 500, 1000});
        nm.createNotificationChannel(silent);
    }
}


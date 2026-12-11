package com.whatnotbot.giveaway

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

class GiveawayAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "GiveawayBot"
        private const val WHATNOT_PACKAGE = "com.whatnot_mobile"

        // Timing
        private const val SCAN_INTERVAL_MS = 1000L
        private const val MIN_TAP_GAP_MS = 400L
        private const val BADGE_TAP_INTERVAL_MS = 4000L
        private const val ENTER_RETAP_GAP_MS = 2000L
        private const val VERIFY_WINDOW_MS = 6000L
        private const val AFTER_ENTER_COOLDOWN_MS = 3000L
        private const val BACKOFF_MS = 20000L
        private const val HEARTBEAT_MS = 30000L

        // Limits
        private const val MAX_ENTER_ATTEMPTS = 3
        private const val MAX_BADGE_TAPS_WITHOUT_ENTER = 3
        private const val MAX_DEPTH = 40
        private const val MAX_NODES = 2500

        // Text matching (all compared lowercase, curly apostrophes normalised)
        private val ENTER_TEXTS = setOf(
            "enter giveaway",
            "follow and enter",
            "follow & enter",
            "join giveaway"
        )
        private const val ENTERED_PREFIX = "you're in the giveaway"

        var instance: GiveawayAccessibilityService? = null
            private set
    }

    // Kept for compatibility / logging only. The scan logic does not depend on it.
    enum class BotState { IDLE, WATCHING, ENTERING, ENTERED, COOLDOWN }

    private class Item(
        val node: AccessibilityNodeInfo,
        val text: String,
        val bounds: Rect
    )

    private val handler = Handler(Looper.getMainLooper())
    private var isScanning = false
    private var currentState = BotState.IDLE

    private var lastTapTime = 0L
    private var lastBadgeTapTime = 0L
    private var lastEnterTapTime = 0L
    private var lastHeartbeat = 0L
    private var cooldownUntil = 0L
    private var backoffUntil = 0L
    private var verifyUntil = 0L
    private var enterAttempts = 0
    private var badgeTapsWithoutEnter = 0

    // The loop always re-posts itself, even after an error, so it can never silently die.
    private val scanRunnable = object : Runnable {
        override fun run() {
            try {
                scanOnce()
            } catch (e: Exception) {
                Log.e(TAG, "Scan error: ${e.message}")
            } finally {
                if (isScanning) {
                    handler.postDelayed(this, SCAN_INTERVAL_MS)
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        Log.d(TAG, "Accessibility Service created")
    }

    override fun onDestroy() {
        super.onDestroy()
        instance = null
        stopScanning()
        Log.d(TAG, "Accessibility Service destroyed")
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        Log.d(TAG, "Accessibility Service connected")
        startScanning()
    }

    // Scanning runs on its own timer. Events are ignored on purpose: Whatnot fires
    // events constantly (video, chat, timers) and reacting to them starved the scan.
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
    }

    override fun onInterrupt() {
        Log.d(TAG, "Accessibility Service interrupted")
    }

    fun startScanning() {
        handler.removeCallbacks(scanRunnable)
        resetCounters()
        isScanning = true
        currentState = BotState.WATCHING
        handler.post(scanRunnable)
        Log.d(TAG, "Started scanning for giveaways")
    }

    fun stopScanning() {
        isScanning = false
        currentState = BotState.IDLE
        handler.removeCallbacks(scanRunnable)
        Log.d(TAG, "Stopped scanning")
    }

    private fun resetCounters() {
        cooldownUntil = 0L
        backoffUntil = 0L
        verifyUntil = 0L
        enterAttempts = 0
        badgeTapsWithoutEnter = 0
    }

    private fun scanOnce() {
        if (!MainActivity.isBotActive) {
            currentState = BotState.IDLE
            return
        }

        val root = rootInActiveWindow ?: return
        try {
            if (root.packageName?.toString() != WHATNOT_PACKAGE) return

            val now = System.currentTimeMillis()

            if (now - lastHeartbeat > HEARTBEAT_MS) {
                lastHeartbeat = now
                Log.d(TAG, "Alive in Whatnot, state=$currentState")
            }

            if (now < cooldownUntil) {
                currentState = BotState.COOLDOWN
                return
            }
            if (now < backoffUntil) return

            if (currentState == BotState.IDLE || currentState == BotState.COOLDOWN) {
                currentState = BotState.WATCHING
            }

            val items = collect(root)
            val screenW = resources.displayMetrics.widthPixels
            val screenH = resources.displayMetrics.heightPixels

            val alreadyIn = items.any { it.text.startsWith(ENTERED_PREFIX) }

            // 1. We just tapped Enter: confirm it worked, then count it once.
            if (verifyUntil > 0L) {
                if (alreadyIn) {
                    verifyUntil = 0L
                    enterAttempts = 0
                    badgeTapsWithoutEnter = 0
                    currentState = BotState.ENTERED
                    cooldownUntil = now + AFTER_ENTER_COOLDOWN_MS
                    incrementGiveawayCount()
                    return
                }
                if (now > verifyUntil) {
                    Log.d(TAG, "Entry not confirmed, will retry if button is still there")
                    verifyUntil = 0L
                }
            }

            // 2. Enter button visible (card is open): tap it.
            val enterItem = items.firstOrNull {
                it.text in ENTER_TEXTS && it.bounds.top < screenH / 2
            }
            if (enterItem != null) {
                badgeTapsWithoutEnter = 0
                if (now - lastEnterTapTime < ENTER_RETAP_GAP_MS) return

                if (enterAttempts >= MAX_ENTER_ATTEMPTS) {
                    Log.d(TAG, "Enter button did not work after $enterAttempts tries, backing off")
                    logVisibleTexts(items, screenH)
                    enterAttempts = 0
                    backoffUntil = now + BACKOFF_MS
                    return
                }

                currentState = BotState.ENTERING
                // Alternate methods between attempts: gesture, accessibility click, gesture.
                val preferClick = enterAttempts % 2 == 1
                if (tapItem(enterItem, preferClick)) {
                    enterAttempts++
                    lastEnterTapTime = now
                    verifyUntil = now + VERIFY_WINDOW_MS
                    Log.d(TAG, "Tapped enter button (attempt $enterAttempts)")
                }
                return
            }

            // 3. Already entered in this giveaway: do nothing, keep watching.
            if (alreadyIn) {
                currentState = BotState.ENTERED
                badgeTapsWithoutEnter = 0
                enterAttempts = 0
                return
            }

            // 4. Collapsed badge visible: tap it to open the card.
            val badge = items.firstOrNull {
                it.text.contains("giveaway") &&
                    it.text !in ENTER_TEXTS &&
                    it.bounds.left > screenW / 2 &&
                    it.bounds.top < screenH / 3
            }
            if (badge != null) {
                if (now - lastBadgeTapTime < BADGE_TAP_INTERVAL_MS) return

                if (badgeTapsWithoutEnter >= MAX_BADGE_TAPS_WITHOUT_ENTER) {
                    Log.d(TAG, "Badge tapped $badgeTapsWithoutEnter times, no Enter button, backing off")
                    logVisibleTexts(items, screenH)
                    badgeTapsWithoutEnter = 0
                    backoffUntil = now + BACKOFF_MS
                    return
                }

                currentState = BotState.WATCHING
                if (tapItem(badge, false)) {
                    lastBadgeTapTime = now
                    badgeTapsWithoutEnter++
                    Log.d(TAG, "Tapped giveaway badge at ${badge.bounds}")
                }
            }
        } finally {
            root.recycle()
        }
    }

    // Flatten the visible tree once per scan (bounded in depth and size).
    private fun collect(root: AccessibilityNodeInfo): List<Item> {
        val out = ArrayList<Item>()
        walk(root, 0, out, IntArray(1))
        return out
    }

    private fun walk(node: AccessibilityNodeInfo, depth: Int, out: MutableList<Item>, counter: IntArray) {
        if (depth > MAX_DEPTH || counter[0] > MAX_NODES) return
        counter[0]++

        val text = node.text?.toString()
        val desc = node.contentDescription?.toString()
        if (!text.isNullOrBlank() || !desc.isNullOrBlank()) {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            if (!rect.isEmpty) {
                if (!text.isNullOrBlank()) out.add(Item(node, normalize(text), rect))
                if (!desc.isNullOrBlank() && desc != text) out.add(Item(node, normalize(desc), rect))
            }
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            walk(child, depth + 1, out, counter)
        }
    }

    private fun normalize(s: String): String {
        return s.replace('\u2019', '\'')
            .replace('\u2018', '\'')
            .replace(Regex("\\s+"), " ")
            .lowercase()
            .trim()
    }

    // Tap using a gesture at the centre of the node, or an accessibility click on the
    // nearest clickable parent. If the preferred method fails, the other is tried.
    private fun tapItem(item: Item, preferClick: Boolean): Boolean {
        return if (preferClick) {
            clickNode(item.node) || performTap(item.bounds.centerX(), item.bounds.centerY())
        } else {
            performTap(item.bounds.centerX(), item.bounds.centerY()) || clickNode(item.node)
        }
    }

    private fun clickNode(start: AccessibilityNodeInfo): Boolean {
        var node: AccessibilityNodeInfo? = start
        var hops = 0
        while (node != null && hops < 6) {
            if (node.isClickable && node.isEnabled) {
                return node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
            node = node.parent
            hops++
        }
        return false
    }

    private fun performTap(x: Int, y: Int): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            return false
        }

        val now = System.currentTimeMillis()
        if (now - lastTapTime < MIN_TAP_GAP_MS) {
            return false
        }

        val path = Path()
        path.moveTo(x.toFloat(), y.toFloat())

        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 100))
            .build()

        val result = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                Log.d(TAG, "Tap completed at ($x, $y)")
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                Log.d(TAG, "Tap cancelled")
            }
        }, null)

        if (result) {
            lastTapTime = now
        }
        return result
    }

    // Debug aid: when stuck, print what is on screen so the log shows the real labels.
    private fun logVisibleTexts(items: List<Item>, screenH: Int) {
        val top = items.filter { it.bounds.top < screenH * 2 / 3 }.take(30)
        for (item in top) {
            Log.d(TAG, "  visible: '${item.text}' at ${item.bounds}")
        }
    }

    private fun incrementGiveawayCount() {
        MainActivity.giveawaysEntered++
        val prefs = getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putInt(MainActivity.KEY_GIVEAWAY_COUNT, MainActivity.giveawaysEntered).apply()
        Log.d(TAG, "Giveaway entered! Total: ${MainActivity.giveawaysEntered}")
    }
}

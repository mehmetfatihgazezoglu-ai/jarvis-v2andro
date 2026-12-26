package com.jarvis.agent

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.coroutines.resume

class JarvisAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: JarvisAccessibilityService? = null
            private set

        fun isRunning(): Boolean = instance != null

        private const val MAX_UI_NODES = 120
    }

    @Volatile
    private var abortRequested: Boolean = false

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        abortRequested = false
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Screen snapshots are pulled on demand during the See -> Think -> Act loop.
    }

    override fun onInterrupt() {
        abortRequested = true
    }

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    fun cancelPendingActions() {
        abortRequested = true
    }

    fun resetAbortFlag() {
        abortRequested = false
    }

    /**
     * Katman 1 (UI Ağacı): Aktif penceredeki görünür ve etkileşimli öğeleri
     * token tasarrufu için boş container'ları filtreleyerek kompakt JSON dizisine dönüştürür.
     */
    fun captureSimplifiedUiTreeJson(): String {
        val root = rootInActiveWindow ?: return "[]"
        val resultArray = JSONArray()
        val rect = Rect()

        try {
            traverseNode(root, resultArray, rect, depth = 0)
        } finally {
            safeRecycle(root)
        }

        return resultArray.toString()
    }

    private fun traverseNode(
        node: AccessibilityNodeInfo,
        output: JSONArray,
        tempRect: Rect,
        depth: Int
    ) {
        if (output.length() >= MAX_UI_NODES || depth > 28) return
        if (!node.isVisibleToUser) return

        node.getBoundsInScreen(tempRect)
        val hasValidBounds = tempRect.width() > 4 && tempRect.height() > 4 &&
            tempRect.right > 0 && tempRect.bottom > 0

        val text = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        val clickable = node.isClickable
        val editable = node.isEditable
        val viewId = node.viewIdResourceName?.substringAfterLast("/") ?: ""
        val shortClass = node.className?.toString()?.substringAfterLast(".") ?: ""

        val isMeaningful = hasValidBounds && (
            clickable ||
                editable ||
                text.isNotEmpty() ||
                desc.isNotEmpty()
            )

        if (isMeaningful) {
            val cx = (tempRect.left + tempRect.right) / 2
            val cy = (tempRect.top + tempRect.bottom) / 2

            val item = JSONObject().apply {
                put("id", viewId)
                put("text", text.take(120))
                put("contentDescription", desc.take(120))
                put("className", shortClass)
                put("clickable", clickable)
                put("editable", editable)
                put(
                    "bounds",
                    JSONArray().apply {
                        put(tempRect.left)
                        put(tempRect.top)
                        put(tempRect.right)
                        put(tempRect.bottom)
                    }
                )
                put(
                    "center",
                    JSONArray().apply {
                        put(cx)
                        put(cy)
                    }
                )
            }
            output.put(item)
        }

        val childCount = node.childCount
        for (i in 0 until childCount) {
            if (output.length() >= MAX_UI_NODES) break
            val child = node.getChild(i) ?: continue
            try {
                traverseNode(child, output, tempRect, depth + 1)
            } finally {
                safeRecycle(child)
            }
        }
    }

    suspend fun tap(x: Float, y: Float, durationMs: Long = 80L): Boolean {
        if (abortRequested) return false
        FloatingHudService.showTapFeedback(x, y)
        val path = Path().apply { moveTo(x, y) }
        return dispatchPathGesture(path, durationMs.coerceIn(40L, 250L))
    }

    suspend fun longPress(x: Float, y: Float, durationMs: Long = 700L): Boolean {
        if (abortRequested) return false
        FloatingHudService.showTapFeedback(x, y)
        val path = Path().apply { moveTo(x, y) }
        return dispatchPathGesture(path, durationMs.coerceIn(500L, 2000L))
    }

    suspend fun swipe(
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        durationMs: Long = 350L
    ): Boolean {
        if (abortRequested) return false
        FloatingHudService.showTapFeedback(x1, y1)
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        return dispatchPathGesture(path, durationMs.coerceIn(150L, 1800L))
    }

    private suspend fun dispatchPathGesture(path: Path, durationMs: Long): Boolean {
        if (abortRequested) return false
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()

        return suspendCancellableCoroutine { continuation ->
            val dispatched = dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        if (continuation.isActive) continuation.resume(true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        if (continuation.isActive) continuation.resume(false)
                    }
                },
                null
            )
            if (!dispatched && continuation.isActive) {
                continuation.resume(false)
            }
        }
    }

    /**
     * Hedef EditText öğesini bulur ve ACTION_SET_TEXT ile metin yazar.
     * Desteklenmezse pano + ACTION_PASTE yedeğine geçer.
     */
    suspend fun typeText(x: Float?, y: Float?, text: String): Boolean {
        if (abortRequested) return false

        if (x != null && y != null) {
            tap(x, y)
            delay(250L)
        }

        if (abortRequested) return false
        val root = rootInActiveWindow ?: return false
        var targetNode: AccessibilityNodeInfo? = null

        try {
            targetNode = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                ?.takeIf { it.isEditable }
                ?: if (x != null && y != null) {
                    findEditableNodeAt(root, x.toInt(), y.toInt())
                } else {
                    null
                }
                ?: findFirstEditableNode(root)

            if (targetNode == null) return false

            val setTextArgs = Bundle().apply {
                putCharSequence(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                    text
                )
            }
            val directSuccess = targetNode.performAction(
                AccessibilityNodeInfo.ACTION_SET_TEXT,
                setTextArgs
            )
            if (directSuccess) return true

            // Yedek mekanizma: Pano + Yapıştır
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("jarvis_input", text))
            targetNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            delay(100L)
            return targetNode.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        } finally {
            if (targetNode != null && targetNode !== root) {
                safeRecycle(targetNode)
            }
            safeRecycle(root)
        }
    }

    private fun findEditableNodeAt(
        node: AccessibilityNodeInfo,
        x: Int,
        y: Int
    ): AccessibilityNodeInfo? {
        if (!node.isVisibleToUser) return null
        val rect = Rect()
        node.getBoundsInScreen(rect)
        if (!rect.contains(x, y)) return null

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val match = findEditableNodeAt(child, x, y)
            if (match != null) {
                if (match !== child) safeRecycle(child)
                return match
            }
            safeRecycle(child)
        }

        return if (node.isEditable) AccessibilityNodeInfo.obtain(node) else null
    }

    private fun findFirstEditableNode(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (!node.isVisibleToUser) return null
        if (node.isEditable) return AccessibilityNodeInfo.obtain(node)

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val match = findFirstEditableNode(child)
            if (match != null) {
                if (match !== child) safeRecycle(child)
                return match
            }
            safeRecycle(child)
        }
        return null
    }

    fun pressBack(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)

    fun pressHome(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)

    fun pressRecents(): Boolean = performGlobalAction(GLOBAL_ACTION_RECENTS)

    /**
     * Paket adıyla veya kullanıcı dostu uygulama adıyla (örn: "WhatsApp", "YouTube") uygulamayı başlatır.
     */
    fun openApp(appNameOrPackage: String): Boolean {
        val query = appNameOrPackage.trim()
        if (query.isEmpty()) return false

        val pm = packageManager

        // 1) Doğrudan paket adı denemesi
        pm.getLaunchIntentForPackage(query)?.let { directIntent ->
            directIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            startActivity(directIntent)
            return true
        }

        // 2) Yüklü başlatılabilir uygulamalar arasında ad eşleştirme
        val launcherIntent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        val normalizedQuery = query.lowercase(Locale("tr", "TR"))
        val resolvedApps = pm.queryIntentActivities(launcherIntent, 0)

        val exactMatch = resolvedApps.firstOrNull { info ->
            val label = info.loadLabel(pm).toString().lowercase(Locale("tr", "TR"))
            label == normalizedQuery
        }

        val partialMatch = exactMatch ?: resolvedApps.firstOrNull { info ->
            val label = info.loadLabel(pm).toString().lowercase(Locale("tr", "TR"))
            val pkg = info.activityInfo.packageName.lowercase(Locale.ROOT)
            label.contains(normalizedQuery) || normalizedQuery.contains(label) || pkg.contains(normalizedQuery)
        }

        val targetPackage = partialMatch?.activityInfo?.packageName ?: return false
        val launchIntent = pm.getLaunchIntentForPackage(targetPackage) ?: return false
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        startActivity(launchIntent)
        return true
    }

    @Suppress("DEPRECATION")
    private fun safeRecycle(node: AccessibilityNodeInfo) {
        try {
            node.recycle()
        } catch (_: IllegalStateException) {
            // Node already recycled on newer Android versions.
        }
    }
}

package com.rustedwarfare.reforge.pc

import com.badlogic.gdx.Gdx
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3Graphics
import com.badlogic.gdx.utils.Os
import com.badlogic.gdx.utils.SharedLibraryLoader
import com.rustedwarfare.reforge.client.BootstrapScreen
import com.rustedwarfare.reforge.client.UserSettings.DisplayMode
import org.lwjgl.glfw.GLFW.*
import org.lwjgl.glfw.GLFWNativeWin32
import org.lwjgl.system.JNI
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryUtil.memAddress
import org.lwjgl.system.windows.WindowsLibrary

/** All operations run on the owning GLFW thread. No native work in the launcher constructor. */
internal class PcWindowAndImeBridge(
    private val windows: Boolean = SharedLibraryLoader.os == Os.Windows,
    private val exclusiveAvailable: (Long) -> Boolean = { glfwGetVideoModes(it)?.hasRemaining() == true },
) : BootstrapScreen.DesktopWindow {
    internal data class Bounds(val x: Int, val y: Int, val width: Int, val height: Int)
    private val handle get() = (Gdx.graphics as Lwjgl3Graphics).window.windowHandle
    private var restored: Bounds? = null
    private var ime: WindowIme? = null
    private var closed = false

    fun bounds(): Bounds {
        val x = IntArray(1)
        val y = IntArray(1)
        val w = IntArray(1)
        val h = IntArray(1)
        glfwGetWindowPos(handle, x, y)
        glfwGetWindowSize(handle, w, h)
        return Bounds(x[0], y[0], w[0], h[0])
    }

    private fun monitor(window: Bounds): Long {
        val list = glfwGetMonitors() ?: return glfwGetPrimaryMonitor()
        val x = IntArray(1)
        val y = IntArray(1)
        var best = glfwGetPrimaryMonitor()
        var largest = 0L
        for (index in 0 until list.limit()) {
            val id = list[index]
            val mode = glfwGetVideoMode(id) ?: continue
            glfwGetMonitorPos(id, x, y)
            val width = minOf(window.x + window.width, x[0] + mode.width()) - maxOf(window.x, x[0])
            val height = minOf(window.y + window.height, y[0] + mode.height()) - maxOf(window.y, y[0])
            if (width > 0 && height > 0 && width.toLong() * height > largest) {
                best = id
                largest = width.toLong() * height
            }
        }
        return best
    }

    override fun switchTo(mode: DisplayMode): DisplayMode {
        val id = handle
        if (mode == DisplayMode.WINDOWED) {
            val b = restored ?: return mode
            glfwSetWindowAttrib(id, GLFW_DECORATED, GLFW_TRUE)
            glfwSetWindowMonitor(id, 0L, b.x, b.y, b.width, b.height, GLFW_DONT_CARE)
            restored = null
            return mode
        }
        val current = bounds()
        val display = monitor(current)
        if (display == 0L) return DisplayMode.WINDOWED
        val native = glfwGetVideoMode(display)
        val x = IntArray(1)
        val y = IntArray(1)
        glfwGetMonitorPos(display, x, y)
        if (restored == null) restored = current
        if (mode == DisplayMode.EXCLUSIVE && native != null && runCatching {
                if (!exclusiveAvailable(display)) return@runCatching false
                glfwSetWindowMonitor(id, display, 0, 0, native.width(), native.height(), native.refreshRate())
                glfwGetWindowMonitor(id) == display
            }.getOrDefault(false)
        ) return mode

        glfwSetWindowAttrib(id, GLFW_DECORATED, GLFW_FALSE)
        val width = intArrayOf(native?.width() ?: current.width)
        val height = intArrayOf(native?.height() ?: current.height)
        if (native == null) glfwGetMonitorWorkarea(display, x, y, width, height)
        glfwSetWindowMonitor(id, 0L, x[0], y[0], width[0], height[0], GLFW_DONT_CARE)
        return DisplayMode.BORDERLESS
    }

    override fun focus(editing: Boolean, x: Int, y: Int, height: Int) {
        if (!windows || closed) return
        val current = ime ?: WindowIme(GLFWNativeWin32.glfwGetWin32Window(handle)).also { ime = it }
        current.focus(editing, x, y, height)
    }

    internal fun context() = ime?.context() ?: 0L
    internal val candidate get() = ime?.candidate

    override fun close() {
        closed = true
        ime?.close()
        ime = null
    }
}

/** The HIMC belongs to Windows. Only borrow it, then put it back before window teardown. */
private class WindowIme(private val hwnd: Long) : AutoCloseable {
    private val library = WindowsLibrary("imm32.dll")
    private fun proc(name: String) = library.getFunctionAddress(name).also { check(it != 0L) }
    private val associate = proc("ImmAssociateContext")
    private val get = proc("ImmGetContext")
    private val release = proc("ImmReleaseContext")
    private val composition = proc("ImmSetCompositionWindow")
    private val candidates = proc("ImmSetCandidateWindow")
    private var detached = JNI.callPPP(hwnd, 0L, associate)
    private var active = false
    var candidate: Pair<Int, Int>? = null
        private set

    fun context(): Long {
        val current = JNI.callPP(hwnd, get)
        if (current != 0L) JNI.callPPI(hwnd, current, release)
        return current
    }

    fun focus(editing: Boolean, x: Int, y: Int, height: Int) {
        if (editing != active) {
            active = editing
            if (editing) JNI.callPPP(hwnd, detached, associate)
            else detached = JNI.callPPP(hwnd, 0L, associate)
            candidate = null
        }
        if (!editing || height <= 0 || detached == 0L) return
        if (candidate?.first == x && candidate?.second == y + height) return
        MemoryStack.stackPush().use { stack ->
            // COMPOSITIONFORM: CFS_POINT, POINT, unused RECT.
            val line = stack.callocInt(7).put(0, 2).put(1, x).put(2, y)
            // CANDIDATEFORM: list 0, CFS_CANDIDATEPOS, POINT, unused RECT.
            val list = stack.callocInt(8).put(1, 0x40).put(2, x).put(3, y + height)
            JNI.callPPI(detached, memAddress(line), composition)
            if (JNI.callPPI(detached, memAddress(list), candidates) != 0) candidate = x to (y + height)
        }
    }

    override fun close() {
        if (!active && detached != 0L) JNI.callPPP(hwnd, detached, associate)
        library.free()
    }
}

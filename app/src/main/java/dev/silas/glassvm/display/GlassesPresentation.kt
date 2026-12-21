package dev.silas.glassvm.display

import android.app.Presentation
import android.content.Context
import android.graphics.Color
import android.os.Bundle
import android.view.Display
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.WindowManager
import android.widget.FrameLayout

/**
 * Full-screen window on the glasses with nothing but the VM's picture. It never takes focus, so the
 * phone keeps the mouse capture and the keyboard.
 */
class GlassesPresentation(
    context: Context,
    display: Display,
    private val onFailure: (String) -> Unit,
) : Presentation(context, display) {
    private var presenter: Presenter? = null
    private var framebuffer: SharedFramebuffer? = null
    private var root: FrameLayout? = null

    val frames: Long get() = presenter?.frames ?: 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window?.run {
            addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            setBackgroundDrawableResource(android.R.color.black)
        }
        root = FrameLayout(context).apply { setBackgroundColor(Color.BLACK) }.also(::setContentView)
    }

    /** Shows this memory's pictures, or black for null. Call after [show]. */
    fun setFramebuffer(new: SharedFramebuffer?) {
        if (new === framebuffer) return
        framebuffer = new
        val root = root ?: return
        root.removeAllViews() // destroys the surface, which closes the presenter
        if (new == null) return
        val surface = SurfaceView(context)
        surface.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                presenter = Presenter(new, holder.surface, onFailure)
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                presenter?.close()
                presenter = null
            }
        })
        // The desktop has the display's own resolution, so this fills it without scaling.
        root.addView(surface, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT, Gravity.CENTER))
    }
}

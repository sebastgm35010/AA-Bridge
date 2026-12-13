package dev.caraalink.video

import android.app.Presentation
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.util.TypedValue
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import dev.caraalink.R

/** Full-screen Geely Control Hub & status view whenever Android Auto isn't projecting. */
class CarStatusPresentation(
    context: Context,
    display: Display,
    private val screen: CarScreen,
    private val onOpenAa: () -> Unit,
    /** Which payment the support page shows; Developer tools overrides it to capture both. */
    private val egypt: Boolean = dev.caraalink.support.SupportAsk.inEgypt(context),
    private val hubState: CarHubState = CarHubState(),
    private val hubActions: CarHubActions = CarHubActions(onOpenLocalAa = onOpenAa),
) : Presentation(context, display) {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (screen == CarScreen.SUPPORT) {
            setContentView(supportPage())
            return
        }
        setContentView(CarHubViewBuilder(context).buildScreen(screen, hubState, hubActions))
    }

    private fun text(res: Int, size: Float, color: Int, bold: Boolean = false) = TextView(context).apply {
        setText(res)
        textSize = size
        setTextColor(color)
        gravity = Gravity.CENTER
        if (bold) typeface = Typeface.DEFAULT_BOLD
        layoutParams = spaced()
    }

    /** Monthly support page: Arabic text on the right, the two QR codes on the left. */
    private fun supportPage(): View {
        val words = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            addView(text(R.string.support_if_helped, 30f, TEXT, bold = true))
            addView(text(R.string.car_support_line, 20f, MUTED))
            addView(openButton(R.string.car_support_open_aa), spaced(top = dp(28)))
        }
        val codes = if (egypt) instapayCard() else paypalCard()
        val portrait = context.resources.displayMetrics.run { heightPixels > widthPixels }
        val row = LinearLayout(context).apply {
            orientation = if (portrait) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(32), dp(24), dp(32), dp(24))
            if (portrait) {
                addView(words)
                addView(codes, spaced(top = dp(40)))
            } else {
                addView(words, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(codes)
            }
        }
        return FrameLayout(context).apply {
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setBackgroundColor(BACKGROUND)
            addView(row, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
    }

    private fun instapayCard() = ImageView(context).apply {
        setImageResource(R.drawable.instapay_card)
        adjustViewBounds = true
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(CARD_DP))
        background = GradientDrawable().apply { setColor(Color.WHITE); cornerRadius = dp(14).toFloat() }
        clipToOutline = true
    }

    private fun paypalCard() = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        setPadding(dp(20), dp(18), dp(20), dp(16))
        background = GradientDrawable().apply { setColor(Color.WHITE); cornerRadius = dp(14).toFloat() }
        addView(ImageView(context).apply { setImageResource(R.drawable.paypal_logo); adjustViewBounds = true },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(30)))
        addView(ImageView(context).apply { setImageResource(R.drawable.qr_paypal) },
            LinearLayout.LayoutParams(dp(QR_DP), dp(QR_DP)).apply { topMargin = dp(10) })
        addView(TextView(context).apply {
            text = "paypal.me/alimorgaan"
            textSize = 15f
            setTextColor(Color.parseColor("#1E2A3A"))
            typeface = Typeface.DEFAULT_BOLD
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })
    }

    private fun openButton(label: Int = R.string.car_open_aa) = TextView(context).apply {
        setText(label)
        textSize = 22f
        setTextColor(Color.WHITE)
        typeface = Typeface.DEFAULT_BOLD
        setPadding(dp(40), dp(18), dp(40), dp(18))
        background = GradientDrawable().apply { setColor(BRAND); cornerRadius = dp(40).toFloat() }
        isClickable = true
        setOnClickListener { onOpenAa() }
    }

    private fun spaced(width: Int = ViewGroup.LayoutParams.WRAP_CONTENT, height: Int = ViewGroup.LayoutParams.WRAP_CONTENT, top: Int = dp(16)) =
        LinearLayout.LayoutParams(width, height).apply { topMargin = top }

    private fun dp(v: Int) = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), context.resources.displayMetrics,
    ).toInt()

    private companion object {
        val BACKGROUND = Color.parseColor("#0A0E12")
        val BRAND = Color.parseColor("#0D9488")
        val MUTED = Color.parseColor("#8AA3A8")
        val TEXT = Color.parseColor("#E8F1F2")
        const val QR_DP = 200
        const val CARD_DP = 360
    }
}

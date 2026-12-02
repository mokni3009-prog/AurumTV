package com.aurumtv.app.ui

import android.text.TextUtils
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import com.aurumtv.app.R
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Literal Android mapping of prototype v49's opening-screen CSS.
 *
 * The prototype does not use fixed display sizes: logo/card widths are
 * `min()` / `clamp()` formulas in vw/vh, and the 760 / 600 / 460px
 * max-height breakpoints (plus the later max-width rules, in cascade
 * order) shrink padding, gaps, fields and buttons. Copying only the
 * headline px values into fixed dp was the clipping defect; this file
 * therefore evaluates the same formulas against the actual window
 * size in dp and re-evaluates on every window-size change (rotation,
 * keyboard resize, split-screen).
 */
object FirstScreenResponsive {

    fun bindSplash(root: View) {
        bind(root) { w, h -> applySplash(root, w, h) }
    }

    fun bindLogin(root: View) {
        bind(root) { w, h -> applyLogin(root, w, h) }
    }

    /** Loading overlay shares the login window's viewport. */
    fun bindLoading(viewportRoot: View, loadingRoot: View) {
        bind(viewportRoot) { w, h -> applyLoading(loadingRoot, w, h) }
    }

    /**
     * Prototype overlay panels: width min(cap, fraction of vw),
     * max-height fraction of the viewport, internal scrolling.
     */
    fun bindOverlayPanel(
        root: View,
        panel: MaxHeightScrollView,
        widthCapDp: Float,
        widthFraction: Float,
        maxHeightFraction: Float,
        maxHeightCapDp: Float = Float.MAX_VALUE,
    ) {
        bind(root) { w, h ->
            setWidth(panel, min(widthCapDp, w * widthFraction))
            panel.maxHeightPx = dp(panel, min(maxHeightCapDp, h * maxHeightFraction))
        }
    }

    private fun bind(root: View, apply: (Float, Float) -> Unit) {
        val config = root.resources.configuration
        if (config.screenWidthDp > 0 && config.screenHeightDp > 0) {
            apply(config.screenWidthDp.toFloat(), config.screenHeightDp.toFloat())
        }
        var lastWidth = -1
        var lastHeight = -1
        root.addOnLayoutChangeListener { _, left, top, right, bottom, _, _, _, _ ->
            val width = right - left
            val height = bottom - top
            if (width > 0 && height > 0 && (width != lastWidth || height != lastHeight)) {
                lastWidth = width
                lastHeight = height
                val density = root.resources.displayMetrics.density
                apply(width / density, height / density)
            }
        }
    }

    // ------------------------------------------------------------------
    // Splash — #splash / .splash-* (+ max-height 760/600/460, and the
    // later @media max-width:820px logo rule, which wins the cascade).
    // ------------------------------------------------------------------
    private fun applySplash(root: View, w: Float, h: Float) {
        val content = root.findViewById<View>(R.id.splashContent)
        val logo = root.findViewById<ImageView>(R.id.splashLogo)
        val bar = root.findViewById<ProgressBar>(R.id.splashProgress)
        val meta = root.findViewById<View>(R.id.splashMeta)
        val status = root.findViewById<TextView>(R.id.splashStatus)
        val pct = root.findViewById<TextView>(R.id.splashPct)
        val promises = root.findViewById<View>(R.id.splashPromises)
        val skip = root.findViewById<Button>(R.id.btnSkip)

        val gap: Float
        val padding: Float
        var logoWidth: Float
        when {
            h <= 460f -> {
                gap = 6f; padding = 12f
                logoWidth = min(110f, min(w * 0.38f, h * 0.22f))
            }
            h <= 600f -> {
                gap = 8f; padding = 12f
                logoWidth = min(150f, min(w * 0.46f, h * 0.26f))
            }
            h <= 760f -> {
                gap = 10f; padding = 16f
                logoWidth = min(200f, min(w * 0.54f, h * 0.30f))
            }
            else -> {
                gap = 14f; padding = 24f
                logoWidth = min(252f, min(w * 0.60f, h * 0.36f))
            }
        }
        // Later in the stylesheet than the max-height blocks:
        // @media (max-width:820px){ .splash-logo{width:min(200px,56vw)} }
        if (w <= 820f) logoWidth = min(200f, w * 0.56f)

        setPadding(content, padding)
        setWidth(logo, logoWidth)

        val barWidth = min(320f, w * 0.78f)
        setWidth(bar, barWidth)
        setWidth(meta, barWidth)
        setMarginTop(bar, gap)
        setMarginTop(meta, gap)
        status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
        pct.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)

        val promiseText: Float
        val promiseGap: Float
        val promiseMarginTop: Float
        when {
            h <= 460f -> { promiseText = 11.5f; promiseGap = 10f; promiseMarginTop = 2f }
            h <= 600f -> { promiseText = 12f; promiseGap = 14f; promiseMarginTop = 2f }
            else -> { promiseText = 13f; promiseGap = 22f; promiseMarginTop = 6f }
        }
        setMarginTop(promises, gap + promiseMarginTop)
        listOf(R.id.splashPromise1, R.id.splashPromise2, R.id.splashPromise3).forEach { id ->
            root.findViewById<TextView>(id)
                .setTextSize(TypedValue.COMPLEX_UNIT_SP, promiseText)
        }
        // The 6dp dot sits inside the prototype's flex gap.
        val dotMargin = ((promiseGap - 6f) / 2f).coerceAtLeast(0f)
        listOf(R.id.splashPromiseDot1, R.id.splashPromiseDot2).forEach { id ->
            setMarginStartEnd(root.findViewById(id), dotMargin)
        }

        val skipMarginTop: Float
        val skipPadV: Float
        val skipPadH: Float
        val skipMinHeight: Float
        if (h <= 600f) {
            skipMarginTop = 4f; skipPadV = 8f; skipPadH = 18f; skipMinHeight = 36f
        } else {
            skipMarginTop = 10f; skipPadV = 10f; skipPadH = 22f; skipMinHeight = 0f
        }
        setMarginTop(skip, gap + skipMarginTop)
        setPadding(skip, skipPadH, skipPadV)
        skip.minHeight = dp(skip, skipMinHeight)
        skip.minWidth = 0
        skip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
    }

    // ------------------------------------------------------------------
    // Login — #login / .login-card / .login-logo / .field / actions.
    // ------------------------------------------------------------------
    private fun applyLogin(root: View, w: Float, h: Float) {
        val viewport = root.findViewById<View>(R.id.loginViewport)
        val card = root.findViewById<MaxHeightScrollView>(R.id.loginCard)
        val content = root.findViewById<View>(R.id.loginCardContent)
        val logo = root.findViewById<ImageView>(R.id.loginLogo)
        val title = root.findViewById<TextView>(R.id.loginTitle)
        val lead = root.findViewById<TextView>(R.id.loginLead)
        val urlLabel = root.findViewById<TextView>(R.id.loginUrlLabel)
        val fieldUrl = root.findViewById<EditText>(R.id.fieldUrl)
        val nameLabel = root.findViewById<TextView>(R.id.loginNameLabel)
        val fieldName = root.findViewById<EditText>(R.id.fieldName)
        val btnAdd = root.findViewById<Button>(R.id.btnAdd)
        val btnFile = root.findViewById<Button>(R.id.btnFile)

        setPadding(viewport, 18f)
        setWidth(card, min(470f, w * 0.94f))
        card.maxHeightPx = dp(card, (h - 36f).coerceAtLeast(0f))
        card.setBackgroundResource(
            if (h <= 600f) R.drawable.bg_login_card_short else R.drawable.bg_login_card,
        )

        var padTop = 28f
        var padSide = 28f
        var padBottom = 24f
        if (h <= 760f) { padTop = 20f; padSide = 24f; padBottom = 18f }
        if (h <= 600f) { padTop = 16f; padSide = 22f; padBottom = 14f }
        // @media (max-width:480px) comes later: side padding 18px.
        if (w <= 480f) padSide = 18f
        setPadding(content, padSide, padTop, padBottom)

        val logoWidth = when {
            h <= 460f -> clamp(h * 0.15f, 52f, 72f)
            h <= 600f -> clamp(h * 0.17f, 64f, 96f)
            else -> clamp(h * 0.22f, 84f, 150f)
        }
        setWidth(logo, logoWidth)
        setMarginBottom(logo, 18f)

        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (h <= 600f) 17f else 19f)
        setMarginBottom(title, 4f)

        lead.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (h <= 600f) 12.5f else 13.5f)
        lead.setLineSpacing(0f, if (h <= 600f) 1.45f else 1.5f)
        setMarginBottom(
            lead,
            when {
                h <= 600f -> 10f
                h <= 760f -> 12f
                else -> 16f
            },
        )
        if (h <= 460f) {
            lead.maxLines = 2
            lead.ellipsize = TextUtils.TruncateAt.END
        } else {
            lead.maxLines = Int.MAX_VALUE
            lead.ellipsize = null
        }

        val fieldHeight = when {
            h <= 600f -> 40f
            h <= 760f -> 44f
            else -> 48f
        }
        val fieldMarginBottom = if (h <= 600f) 8f else 12f
        listOf(urlLabel, nameLabel).forEach { label ->
            label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setMarginBottom(label, 6f)
        }
        setMarginTop(nameLabel, 0f)
        listOf(fieldUrl, fieldName).forEach { field ->
            setHeight(field, fieldHeight)
            setPadding(field, 12f, 0f)
            field.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setMarginTop(field, 0f)
            setMarginBottom(field, fieldMarginBottom)
        }

        val actionsMarginTop = when {
            h <= 600f -> 10f
            h <= 760f -> 12f
            else -> 18f
        }
        setMarginTop(btnAdd, actionsMarginTop)
        if (h <= 600f) {
            setPadding(btnAdd, 10f)
            btnAdd.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
        } else {
            setPadding(btnAdd, 13f)
            btnAdd.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
        }
        btnAdd.minHeight = 0

        setMarginTop(btnFile, if (h <= 600f) 7f else 9f)
        if (h <= 600f) {
            setPadding(btnFile, 10f, 9f)
            btnFile.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            btnFile.minHeight = dp(btnFile, 36f)
        } else {
            setPadding(btnFile, 16f, 11f)
            btnFile.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            btnFile.minHeight = 0
        }
    }

    // ------------------------------------------------------------------
    // Loading — #loading / .load-card / .load-*.
    // ------------------------------------------------------------------
    private fun applyLoading(root: View, w: Float, h: Float) {
        val viewport = root.findViewById<View>(R.id.loadingViewport)
        val card = root.findViewById<MaxHeightScrollView>(R.id.loadCard)
        val content = root.findViewById<View>(R.id.loadCardContent)
        val logo = root.findViewById<ImageView>(R.id.loadLogo)
        val title = root.findViewById<TextView>(R.id.loadTitle)
        val lead = root.findViewById<TextView>(R.id.loadLead)
        val server = root.findViewById<View>(R.id.loadServer)
        val cats = root.findViewById<View>(R.id.loadCats)
        val steps = root.findViewById<View>(R.id.loadSteps)
        val note = root.findViewById<TextView>(R.id.loadNote)
        val cancel = root.findViewById<Button>(R.id.btnLoadCancel)
        val short = h <= 600f

        setPadding(viewport, 18f)
        setWidth(card, min(600f, w * 0.94f))
        card.maxHeightPx = dp(card, (h - 36f).coerceAtLeast(0f))

        var padTop = 24f
        var padSide = 28f
        var padBottom = 22f
        if (h <= 760f) { padTop = 22f; padSide = 24f; padBottom = 22f }
        if (short) { padTop = 18f; padSide = 20f; padBottom = 18f }
        if (w <= 480f) padSide = 16f
        setPadding(content, padSide, padTop, padBottom)

        if (short) {
            setWidth(logo, clamp(h * 0.11f, 48f, 72f))
            setMarginBottom(logo, 6f)
        } else {
            setWidth(logo, clamp(h * 0.14f, 64f, 104f))
            setMarginBottom(logo, 10f)
        }

        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (short) 18f else 21f)
        setMarginBottom(title, 4f)

        lead.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
        lead.setLineSpacing(0f, 1.5f)
        setMarginTop(lead, 0f)
        setMarginBottom(lead, if (short) 10f else 14f)
        // max-width:48ch — ch is the width of the "0" glyph.
        lead.maxWidth = (lead.paint.measureText("0") * 48f).roundToInt()

        setPadding(server, if (short) 12f else 14f, if (short) 6f else 8f)
        setMarginBottom(server, if (short) 10f else 16f)

        setMarginBottom(cats, if (short) 10f else 14f)
        val catIds = listOf(
            Triple(R.id.loadCatChannels, R.id.loadCountChannels, R.id.loadStatusChannels),
            Triple(R.id.loadCatMovies, R.id.loadCountMovies, R.id.loadStatusMovies),
            Triple(R.id.loadCatSeries, R.id.loadCountSeries, R.id.loadStatusSeries),
        )
        catIds.forEachIndexed { index, (catId, countId, statusId) ->
            val cat = root.findViewById<View>(catId)
            if (short) setPadding(cat, 11f, 8f, 9f) else setPadding(cat, 13f, 11f, 12f)
            setMarginTop(cat, if (index == 0) 0f else if (short) 7f else 10f)
            root.findViewById<TextView>(countId)
                .setTextSize(TypedValue.COMPLEX_UNIT_SP, if (short) 17f else 20f)
            val status = root.findViewById<TextView>(statusId)
            status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(status, 9f, 4f)
        }
        listOf(
            R.id.loadCatTitleChannels, R.id.loadCatTitleMovies, R.id.loadCatTitleSeries,
        ).forEach { id ->
            root.findViewById<TextView>(id)
                .setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
        }

        setMarginTop(steps, 0f)
        setMarginBottom(steps, 12f)

        note.visibility = if (short) View.GONE else View.VISIBLE
        note.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        note.setLineSpacing(0f, 1.5f)

        setMarginTop(cancel, 14f)
        setPadding(cancel, 16f, 11f)
        cancel.minHeight = 0
        cancel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
    }

    // ------------------------------------------------------------------
    private fun clamp(value: Float, minValue: Float, maxValue: Float): Float =
        value.coerceIn(minValue, maxValue)

    private fun dp(view: View, value: Float): Int =
        (value * view.resources.displayMetrics.density).roundToInt()

    private fun setWidth(view: View, widthDp: Float) {
        val params = view.layoutParams ?: return
        val width = dp(view, widthDp)
        if (params.width != width) {
            params.width = width
            view.layoutParams = params
        }
    }

    private fun setHeight(view: View, heightDp: Float) {
        val params = view.layoutParams ?: return
        val height = dp(view, heightDp)
        if (params.height != height) {
            params.height = height
            view.layoutParams = params
        }
    }

    private fun setPadding(view: View, allDp: Float) =
        setPadding(view, allDp, allDp, allDp)

    private fun setPadding(view: View, sideDp: Float, verticalDp: Float) =
        setPadding(view, sideDp, verticalDp, verticalDp)

    private fun setPadding(view: View, sideDp: Float, topDp: Float, bottomDp: Float) {
        view.setPaddingRelative(
            dp(view, sideDp),
            dp(view, topDp),
            dp(view, sideDp),
            dp(view, bottomDp),
        )
    }

    private fun setMarginTop(view: View, marginDp: Float) {
        val params = view.layoutParams as? ViewGroup.MarginLayoutParams ?: return
        val margin = dp(view, marginDp)
        if (params.topMargin != margin) {
            params.topMargin = margin
            view.layoutParams = params
        }
    }

    private fun setMarginBottom(view: View, marginDp: Float) {
        val params = view.layoutParams as? ViewGroup.MarginLayoutParams ?: return
        val margin = dp(view, marginDp)
        if (params.bottomMargin != margin) {
            params.bottomMargin = margin
            view.layoutParams = params
        }
    }

    private fun setMarginStartEnd(view: View, marginDp: Float) {
        val params = view.layoutParams as? ViewGroup.MarginLayoutParams ?: return
        val margin = dp(view, marginDp)
        if (params.marginStart != margin || params.marginEnd != margin) {
            params.marginStart = margin
            params.marginEnd = margin
            view.layoutParams = params
        }
    }
}

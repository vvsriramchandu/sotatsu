package eu.kanade.tachiyomi.ui.reader.viewer.pager

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.RectF
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.viewer.ReaderPageErrorView
import eu.kanade.tachiyomi.ui.reader.viewer.ReaderPageImageView
import eu.kanade.tachiyomi.ui.reader.viewer.ReaderProgressIndicator
import eu.kanade.tachiyomi.ui.reader.viewer.panel.PanelDetector
import eu.kanade.tachiyomi.ui.reader.viewer.processPagedImage
import eu.kanade.tachiyomi.widget.ViewPagerAdapter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import logcat.LogPriority
import okio.Buffer
import tachiyomi.core.common.util.system.ImageUtil
import tachiyomi.core.common.util.system.logcat

/**
 * View of the ViewPager that contains a page of a chapter.
 */
@SuppressLint("ViewConstructor")
class PagerPageHolder(
    readerThemedContext: Context,
    val viewer: PagerViewer,
    val page: ReaderPage,
) : ReaderPageImageView(readerThemedContext), ViewPagerAdapter.PositionableView {

    /**
     * Item that identifies this view. Needed by the adapter to not recreate views.
     */
    override val item
        get() = page

    /**
     * Loading progress bar to indicate the current progress.
     */
    private var progressIndicator: ReaderProgressIndicator? = null // = ReaderProgressIndicator(readerThemedContext)

    /**
     * Error layout to show when the image fails to load.
     */
    private var errorLayout: ReaderPageErrorView? = null

    private val scope = MainScope()

    /**
     * Job for loading the page and processing changes to the page's status.
     */
    private var loadJob: Job? = null

    private var panelJob: Job? = null

    /** Panels in reading order, empty until detected or for full page art. */
    private var panels: List<RectF> = emptyList()

    /** The view on screen among [panelViews], -1 until the page is placed. */
    private var panelIndex = -1

    /** Whether the page was reached going back, so that it is read from its end. */
    private var arrivedBackward = false

    private var detectionDone = false
    private var tapWaiting = false

    init {
        pageColorFilter = viewer.pageColorFilter
        loadJob = scope.launch { loadPageAndProcessStatus() }
    }

    /**
     * Called when this view is detached from the window. Unsubscribes any active subscription.
     */
    @SuppressLint("ClickableViewAccessibility")
    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        loadJob?.cancel()
        loadJob = null
        panelJob?.cancel()
        panelJob = null
    }

    private fun initProgressIndicator() {
        if (progressIndicator == null) {
            progressIndicator = ReaderProgressIndicator(context)
            addView(progressIndicator)
        }
    }

    /**
     * Loads the page and processes changes to the page's status.
     *
     * Returns immediately if the page has no PageLoader.
     * Otherwise, this function does not return. It will continue to process status changes until
     * the Job is cancelled.
     */
    private suspend fun loadPageAndProcessStatus() {
        val loader = page.chapter.pageLoader ?: return

        supervisorScope {
            launch(Dispatchers.IO) {
                loader.loadPage(page)
            }
            page.statusFlow.collectLatest { state ->
                when (state) {
                    Page.State.Queue -> setQueued()
                    Page.State.LoadPage -> setLoading()
                    Page.State.DownloadImage -> {
                        setDownloading()
                        page.progressFlow.collectLatest { value ->
                            progressIndicator?.setProgress(value)
                        }
                    }
                    Page.State.Ready -> setImage()
                    is Page.State.Error -> setError(state.error)
                }
            }
        }
    }

    /**
     * Called when the page is queued.
     */
    private fun setQueued() {
        initProgressIndicator()
        progressIndicator?.show()
        removeErrorLayout()
    }

    /**
     * Called when the page is loading.
     */
    private fun setLoading() {
        initProgressIndicator()
        progressIndicator?.show()
        removeErrorLayout()
    }

    /**
     * Called when the page is downloading.
     */
    private fun setDownloading() {
        initProgressIndicator()
        progressIndicator?.show()
        removeErrorLayout()
    }

    /**
     * Called when the page is ready.
     */
    private suspend fun setImage() {
        progressIndicator?.setProgress(0)

        val streamFn = page.stream ?: return

        try {
            val buffer = withContext(Dispatchers.IO) { streamFn().use { Buffer().readFrom(it) } }
            // Splitting, merging and sampling the background decode the image, which is CPU work
            val (source, isAnimated, background) = withContext(Dispatchers.Default) {
                val source = viewer.simplePaged.processPagedImage(item, buffer, viewer is L2RPagerViewer) {
                    viewer.onPageSplit(item, it)
                }
                val isAnimated = ImageUtil.isAnimatedAndSupported(source)
                val background = if (!isAnimated && viewer.general.automaticBackground) {
                    ImageUtil.chooseBackground(context, source.peek().inputStream())
                } else {
                    null
                }
                Triple(source, isAnimated, background)
            }
            // Copied before the image view consumes the source
            val panelBytes = if (viewer.paged.page.panelByPanel && !isAnimated) {
                withContext(Dispatchers.Default) { source.peek().readByteArray() }
            } else {
                null
            }
            withContext(Dispatchers.Main) {
                panels = emptyList()
                panelIndex = -1
                detectionDone = panelBytes == null
                panelBytes?.let(::detectPanels)
                setImage(
                    source,
                    isAnimated,
                    Config(
                        zoomDuration = viewer.general.doubleTapAnimDuration,
                        minimumScaleType = viewer.paged.page.imageScaleType.value,
                        // Cropping or auto zoom would shift the panel positions
                        cropBorders = viewer.paged.page.cropBorders && panelBytes == null,
                        zoomStartPosition = viewer.imageZoomType,
                        landscapeZoom = viewer.paged.page.landscapeZoom && panelBytes == null,
                    ),
                )
                if (!isAnimated) {
                    pageBackground = background
                }
                removeErrorLayout()
            }
        } catch (e: Throwable) {
            logcat(LogPriority.ERROR, e)
            withContext(Dispatchers.Main) {
                setError(e)
            }
        }
    }

    private fun detectPanels(image: ByteArray) {
        panelJob?.cancel()
        panelJob = scope.launch {
            try {
                panels = PanelDetector.detect(context.applicationContext, image, viewer is R2LPagerViewer) {
                    viewer.isOnScreen(item)
                }
                detectionDone = true
                placePanel()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // Without panels the page simply turns as usual
                detectionDone = true
                logcat(LogPriority.ERROR, e)
            }
        }
    }

    /** What is shown on this page, in order. Null is the whole page. */
    private fun panelViews(): List<RectF?> {
        if (panels.isEmpty()) return emptyList()
        val steps = splitPanels(panels, viewer is R2LPagerViewer)
        if (steps.isEmpty()) return emptyList()
        val before: List<RectF?> = if (viewer.paged.page.panelFullBefore) listOf(null) else emptyList()
        val after: List<RectF?> = if (viewer.paged.page.panelFullAfter) listOf(null) else emptyList()
        return before + steps + after
    }

    /** The whole panel that a view belongs to, so that its neighbours are hidden. */
    private fun maskFor(view: RectF?): RectF? {
        if (view == null || !viewer.paged.page.panelMask) return null
        val panel = panels
            .filter { it.contains(view.centerX(), view.centerY()) }
            .minByOrNull { it.width() * it.height() }
            ?: view
        // A little room, so that borders and lettering are not clipped
        return RectF(panel.left - 0.008f, panel.top - 0.006f, panel.right + 0.008f, panel.bottom + 0.006f)
    }

    private fun placePanel() {
        if (panelIndex != -1) return
        val views = panelViews()
        if (views.isEmpty()) return
        val index = if (arrivedBackward) views.lastIndex else 0
        if (!showPanel(views[index], 1, maskFor(views[index]))) return
        panelIndex = index
        if (tapWaiting) {
            tapWaiting = false
            // Showing the first panel already answers the tap; from the whole page, move on once
            if (views[index] == null) stepPanel(!arrivedBackward)
        }
    }

    /**
     * Moves to the next or previous panel. Returns false when the page should turn instead.
     */
    fun stepPanel(forward: Boolean): Boolean {
        val views = panelViews()
        if (panelIndex == -1 || views.isEmpty()) {
            // Still loading or looking for panels: wait here if the tap leads further into this page
            val stillWorking = !detectionDone || (panels.isNotEmpty() && panelIndex == -1)
            if (viewer.paged.page.panelByPanel && stillWorking && forward != arrivedBackward) {
                tapWaiting = true
                return true
            }
            return false
        }
        val next = panelIndex + if (forward) 1 else -1
        if (next !in views.indices) return false
        if (!showPanel(views[next], PANEL_TRANSITION_MS, maskFor(views[next]))) return false
        panelIndex = next
        return true
    }

    override fun onPageSelected(forward: Boolean) {
        super.onPageSelected(forward)
        arrivedBackward = !forward
        panelIndex = -1
        tapWaiting = false
        placePanel()
    }

    /**
     * Called when the page has an error.
     */
    private fun setError(error: Throwable?) {
        detectionDone = true
        progressIndicator?.hide()
        showErrorLayout(error)
    }

    override fun onImageLoaded() {
        super.onImageLoaded()
        progressIndicator?.hide()
        placePanel()
    }

    /**
     * Called when an image fails to decode.
     */
    override fun onImageLoadError(error: Throwable?) {
        super.onImageLoadError(error)
        setError(error)
    }

    /**
     * Called when an image is zoomed in/out.
     */
    override fun onScaleChanged(newScale: Float) {
        super.onScaleChanged(newScale)
        viewer.activity.hideMenu()
    }

    private fun showErrorLayout(error: Throwable?) {
        val errorLayout = errorLayout ?: ReaderPageErrorView(context).also {
            addView(it, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            errorLayout = it
        }
        errorLayout.bind(
            page = page,
            error = error,
            sourceId = viewer.activity.viewModel.manga?.source,
            onButtonPressChange = { pressed -> viewer.pager.setGestureDetectorEnabled(!pressed) },
        )
    }

    /**
     * Removes the decode error layout from the holder, if found.
     */
    private fun removeErrorLayout() {
        errorLayout?.let(::removeView)
        errorLayout = null
    }
}

private const val PANEL_TRANSITION_MS = 350

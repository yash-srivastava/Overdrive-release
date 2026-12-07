package com.overdrive.app.navmap

import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.drawable.RippleDrawable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.overdrive.app.R
import com.overdrive.app.navmap.glass.MapGlassChrome
import com.overdrive.app.navmap.nav.SearchResult

/**
 * Adapter for the Google-Maps-style autocomplete dropdown under the RoadSense
 * map search bar. Renders each [SearchResult] as a single
 * `item_nav_search_result` row: a leading pin glyph, a primary title, and an
 * optional muted subtitle.
 *
 * <p>The label produced by ForwardGeocoder is a comma-joined string
 * ("name, city, country"); we split it so the first segment is the title and
 * the remainder is the subtitle — a lightweight Gmap-style two-line treatment.
 * No network or disk work happens here (unlike RecordingAdapter's thumbnail
 * loader); rows are pure text, so binding is trivial.
 *
 * <p>Mirrors the app's house adapter pattern ([com.overdrive.app.ui.adapter.RecordingAdapter]):
 * [ListAdapter] + [DiffUtil] + an inner [RecyclerView.ViewHolder].
 */
class NavSearchResultAdapter(
    private val onResultTap: (SearchResult) -> Unit,
    private val onResultLongPress: ((SearchResult) -> Unit)? = null,
    private val onResultRemove: ((SearchResult) -> Unit)? = null
) : ListAdapter<SearchResult, RecyclerView.ViewHolder>(DiffCallback()) {

    /**
     * Whether the current list is the RECENT-searches set (true) vs live autocomplete
     * results (false). When true the trailing remove (✕) is shown so a single recent
     * destination can be deleted in place; live results never show it. Set via
     * [submitRecents] / [submitResults] so the row binding stays trivial.
     */
    private var removable = false

    /** The Google Maps attribution row trails the list while any shown result is Google-sourced. */
    private var attributionShown = false

    /**
     * The map's Glass kit (head unit only): rows, text, icons and the attribution logo follow the map's own day/night
     * and size class. The activity re-binds on the kit's changes. Null (the cluster) keeps the layout's theme look.
     */
    var glass: MapGlassChrome? = null

    /** Submit the RECENT-searches list (rows get a trailing ✕ remove button). */
    fun submitRecents(items: List<SearchResult>) {
        removable = true
        submitList(items) { notifyDataSetChanged() } // re-bind so the ✕ reflects the new mode
    }

    /** Submit LIVE autocomplete results (no remove button). */
    fun submitResults(items: List<SearchResult>) {
        removable = false
        submitList(items) { notifyDataSetChanged() }
    }

    override fun getItemCount(): Int = super.getItemCount() + if (attributionShown) 1 else 0

    override fun getItemViewType(position: Int): Int =
        if (attributionShown && position == super.getItemCount()) VIEW_TYPE_ATTRIBUTION else VIEW_TYPE_RESULT

    // Runs after the list diff is dispatched, so the footer insert/remove lands at the new list end.
    override fun onCurrentListChanged(previousList: List<SearchResult>, currentList: List<SearchResult>) {
        val show = currentList.any { it.source == SOURCE_GOOGLE }
        if (show == attributionShown) return
        attributionShown = show
        if (show) notifyItemInserted(currentList.size) else notifyItemRemoved(currentList.size)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        if (viewType == VIEW_TYPE_ATTRIBUTION) {
            val footer = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_nav_search_attribution, parent, false)
            return AttributionViewHolder(footer)
        }
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_nav_search_result, parent, false)
        return ResultViewHolder(view)
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        if (holder is AttributionViewHolder) {
            holder.bind(glass?.night ?: systemNight(holder.itemView))
            return
        }
        (holder as ResultViewHolder).bind(getItem(position))
    }

    /** Non-clickable Google Maps logo row; never reaches the row callbacks. White on night glass, grey on day. */
    private class AttributionViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val logo: ImageView = itemView.findViewById(R.id.ivSearchAttributionLogo)

        fun bind(night: Boolean) {
            logo.setImageResource(if (night) R.drawable.google_maps_logo_white else R.drawable.google_maps_logo_gray)
        }
    }

    private fun systemNight(v: View) =
        (v.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    inner class ResultViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val ivIcon: ImageView = itemView.findViewById(R.id.ivResultIcon)
        private val tvTitle: TextView = itemView.findViewById(R.id.tvResultTitle)
        private val tvSubtitle: TextView = itemView.findViewById(R.id.tvResultSubtitle)
        private val btnRemove: ImageButton = itemView.findViewById(R.id.btnResultRemove)

        fun bind(result: SearchResult) {
            // Split "name, rest…" so the first segment is the bold title and the
            // remainder is the muted secondary line. Falls back to a single line
            // when the label has no comma.
            val comma = result.label.indexOf(',')
            val secondary = result.secondary?.takeIf { it.isNotBlank() }
            if (secondary != null) {
                // A provider-supplied second line replaces the comma split.
                tvTitle.text = result.label
                tvSubtitle.text = secondary
                tvSubtitle.visibility = View.VISIBLE
            } else if (comma > 0 && comma < result.label.length - 1) {
                tvTitle.text = result.label.substring(0, comma).trim()
                tvSubtitle.text = result.label.substring(comma + 1).trim()
                tvSubtitle.visibility = View.VISIBLE
            } else {
                tvTitle.text = result.label
                tvSubtitle.visibility = View.GONE
            }
            itemView.setOnClickListener { onResultTap(result) }
            // Long-press a result → save it (Home / Work / favourite) without
            // having to compute a route first. No-op when no handler is wired.
            itemView.setOnLongClickListener {
                onResultLongPress?.invoke(result)
                onResultLongPress != null
            }
            // Trailing ✕ — only on recent rows (removable) with a handler wired.
            // Deletes just this recent entry; never fires the row tap.
            if (removable && onResultRemove != null) {
                btnRemove.visibility = View.VISIBLE
                btnRemove.setOnClickListener { onResultRemove.invoke(result) }
            } else {
                btnRemove.visibility = View.GONE
                btnRemove.setOnClickListener(null)
            }
            glass?.let { paint(it) }
        }

        /** The Glass kit's row: a rounded ripple on the glass, the pin on a soft disc, text in the map's colours. */
        private fun paint(g: MapGlassChrome) {
            val c = g.colors
            g.row(itemView, c = c)
            g.text(tvTitle, c = c)
            g.text(tvSubtitle, secondary = true, c = c)
            g.icon(ivIcon, secondary = true, disc = true, c = c)
            g.icon(btnRemove, secondary = true, c = c)
            // the theme's borderless ripple follows the system's day/night, not the map's
            btnRemove.background = RippleDrawable(ColorStateList.valueOf(c.ripple), null, null)
        }
    }

    private class DiffCallback : DiffUtil.ItemCallback<SearchResult>() {
        // Place predictions carry NaN coordinates (NaN != NaN), so they match on place id.
        override fun areItemsTheSame(oldItem: SearchResult, newItem: SearchResult): Boolean =
            if (oldItem.placeId != null || newItem.placeId != null) oldItem.placeId == newItem.placeId
            else oldItem.lat == newItem.lat &&
                oldItem.lng == newItem.lng &&
                oldItem.label == newItem.label

        override fun areContentsTheSame(oldItem: SearchResult, newItem: SearchResult): Boolean =
            oldItem == newItem
    }

    private companion object {
        const val VIEW_TYPE_RESULT = 0
        const val VIEW_TYPE_ATTRIBUTION = 1
        const val SOURCE_GOOGLE = "google"
    }
}

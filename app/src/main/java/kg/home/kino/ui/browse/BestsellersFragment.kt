package kg.home.kino.ui.browse

import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.leanback.app.RowsSupportFragment
import androidx.leanback.widget.ArrayObjectAdapter
import androidx.leanback.widget.HeaderItem
import androidx.leanback.widget.ListRow
import androidx.leanback.widget.ListRowPresenter
import androidx.leanback.widget.OnItemViewClickedListener
import androidx.lifecycle.lifecycleScope
import kg.home.kino.R
import kg.home.kino.data.OcApi
import kg.home.kino.data.ProgressStore
import kg.home.kino.ui.common.ContinueCardPresenter
import kg.home.kino.ui.common.HintHeaderItem
import kg.home.kino.ui.common.HintRowHeaderPresenter
import kg.home.kino.ui.common.showRowHintsWhenFocused
import kg.home.kino.ui.common.MovieCardPresenter
import kg.home.kino.ui.common.Nav
import kotlinx.coroutines.async
import kotlinx.coroutines.launch

/**
 * Бестселлеры tab - horizontal rows, like the site's bestsellers page:
 *   Продолжить просмотр (local) · Популярное сейчас · Новинки · bestseller categories
 */
class BestsellersFragment : RowsSupportFragment() {

    private val rowHeaders = HintRowHeaderPresenter()
    private val rows = ArrayObjectAdapter(ListRowPresenter().apply { headerPresenter = rowHeaders })
    private val movieCards = MovieCardPresenter()
    private val continueCards = ContinueCardPresenter(movieCards) { p ->
        progress.remove(p.movieId)
        refreshContinueRow()
    }
    private var continueRow: ListRow? = null
    private lateinit var progress: ProgressStore

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        progress = ProgressStore(requireContext())
        adapter = rows
        onItemViewClickedListener = OnItemViewClickedListener { _, item, _, _ -> Nav.open(requireContext(), item) }
        load()
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        showRowHintsWhenFocused(rowHeaders)
    }

    override fun onResume() {
        super.onResume()
        refreshContinueRow()
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (!hidden) refreshContinueRow()
    }

    private fun load() {
        lifecycleScope.launch {
            try {
                val popular = async { OcApi.popular() }
                val newest = async { OcApi.catalog(0, 30) }
                val best = async { OcApi.bestsellers() }

                addRow(getString(R.string.row_popular), popular.await())
                addRow(getString(R.string.row_new), newest.await().movies)
                best.await().forEach { c -> addRow(c.name, c.movies) }
            } catch (e: Exception) {
                Toast.makeText(requireContext(), getString(R.string.load_error, e.message), Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun addRow(title: String, items: List<Any>) {
        if (items.isEmpty()) return
        val a = ArrayObjectAdapter(movieCards)
        a.addAll(0, items)
        rows.add(ListRow(HeaderItem(title), a))
    }

    /** "Продолжить просмотр" is always the first row when there is something to continue. */
    private fun refreshContinueRow() {
        val items = progress.movies()
        val existing = continueRow
        if (items.isEmpty()) {
            if (existing != null) rows.remove(existing)
            continueRow = null
            return
        }
        val a = ArrayObjectAdapter(continueCards).apply { addAll(0, items) }
        val row = ListRow(HintHeaderItem(getString(R.string.row_continue), getString(R.string.row_continue_hint)), a)
        if (existing != null) rows.replace(rows.indexOf(existing), row) else rows.add(0, row)
        continueRow = row
    }
}

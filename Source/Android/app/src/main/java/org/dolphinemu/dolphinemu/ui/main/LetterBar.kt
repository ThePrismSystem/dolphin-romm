// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.ui.main

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.util.TypedValue
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import androidx.fragment.app.FragmentManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager.widget.ViewPager
import com.google.android.material.color.MaterialColors
import org.dolphinemu.dolphinemu.R
import org.dolphinemu.dolphinemu.adapters.GameAdapter
import org.dolphinemu.dolphinemu.services.GameFileCacheManager
import java.text.Normalizer

/** Letter bar (fork): jumps through the game grid by the first letter of game titles. */
object LetterBar {
    const val LETTERS = "#ABCDEFGHIJKLMNOPQRSTUVWXYZ"
    private val marks = Regex("\\p{M}+")

    /** The letter a title files under: its first letter without accents, or '#' for anything else. */
    fun letterOf(title: String): Char {
        val first = Normalizer.normalize(title.take(1), Normalizer.Form.NFD)
            .replace(marks, "").firstOrNull()?.uppercaseChar()
        return if (first != null && first in 'A'..'Z') first else '#'
    }

    /**
     * Where [letter] starts in [titles], which are in grid order. The grid sorts by title, but
     * titles starting with a symbol or an accented letter sort after Z, so this takes the first
     * title under [letter], else the first under a later letter, else the last title.
     */
    fun positionOf(letter: Char, titles: List<String>): Int? {
        if (titles.isEmpty()) return null
        val target = LETTERS.indexOf(letter)
        val ranks = titles.map { LETTERS.indexOf(letterOf(it)) }
        return ranks.indexOf(target).takeIf { it >= 0 }
            ?: ranks.indexOfFirst { it > target }.takeIf { it >= 0 }
            ?: titles.lastIndex
    }

    /** The letter under a finger at [x] on a bar [width] wide, including past either end. */
    fun letterAt(x: Float, width: Float): Char =
        LETTERS[(x / width * LETTERS.length).toInt().coerceIn(0, LETTERS.lastIndex)]

    /** Scrolls the grid on [pager]'s current tab to the letter touched on [bar]. */
    fun attach(bar: LetterBarView, pager: ViewPager, fragments: FragmentManager) {
        bar.onLetter = { letter ->
            val page = fragments.findFragmentByTag("android:switcher:${pager.id}:${pager.currentItem}")
            val grid = page?.view?.findViewById<RecyclerView>(R.id.grid_games)
            val games = (grid?.adapter as? GameAdapter)?.gameFiles ?: emptyList()
            val titleDatabase = GameFileCacheManager.getTitleDatabase()
            positionOf(letter, games.map { it.getTitle(titleDatabase) })?.let { position ->
                grid!!.stopScroll()
                (grid.layoutManager as? LinearLayoutManager)?.scrollToPositionWithOffset(position, 0)
            }
        }
    }
}

/** A row of the letters in [LetterBar.LETTERS]. Touching or dragging along it reports each letter passed. */
class LetterBarView(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    var onLetter: ((Char) -> Unit)? = null
    private var touched: Char? = null
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 13f, resources.displayMetrics)
    }
    private val letterColor = MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurfaceVariant)
    private val touchedColor = MaterialColors.getColor(this, R.attr.colorPrimary)
    private val height = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 32f, resources.displayMetrics).toInt()

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(
            getDefaultSize(suggestedMinimumWidth, widthMeasureSpec),
            resolveSize(height, heightMeasureSpec)
        )
    }

    override fun onDraw(canvas: Canvas) {
        val cell = width.toFloat() / LetterBar.LETTERS.length
        val baseline = height / 2f - (paint.descent() + paint.ascent()) / 2
        LetterBar.LETTERS.forEachIndexed { i, letter ->
            paint.color = if (letter == touched) touchedColor else letterColor
            paint.isFakeBoldText = letter == touched
            canvas.drawText(letter.toString(), cell * (i + 0.5f), baseline, paint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                parent.requestDisallowInterceptTouchEvent(true)
                val letter = LetterBar.letterAt(event.x, width.toFloat())
                if (letter != touched) {
                    touched = letter
                    invalidate()
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    onLetter?.invoke(letter)
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                touched = null
                invalidate()
                if (event.actionMasked == MotionEvent.ACTION_UP) performClick()
            }
        }
        return true
    }

    override fun performClick(): Boolean = super.performClick()
}

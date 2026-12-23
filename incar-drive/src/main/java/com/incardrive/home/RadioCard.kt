package com.incardrive.home

import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.session.PlaybackState
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.autodrive.radiomaroc.RadioMotion

/**
 * The media card while Radio Maroc & Coran plays, drawn like the radio's own player: the station logo large and
 * unframed, its name, genre and the red LIVE badge, the radio's coloured level meter under the logo, the « RADIO » strip, and the round
 * buttons: previous, play in a large filled circle, next.
 * The card glows in the logo's colour (set by the activity).
 */
internal class RadioCard(private val home: HomeActivity, private val command: (Long) -> Unit) {
    /** The Cabine's last radios: what to show, and what a tap does. Set by the activity. */
    var recents: () -> List<RecentMedia.Item> = { emptyList() }
    var cover: (RecentMedia.Item) -> android.graphics.Bitmap? = { null }
    var playRecent: (RecentMedia.Item) -> Unit = {}
    var browse: () -> Unit = {}
    /** Cabine: back to its tabs (Accueil, Radio, Lecteur, Applis) while the radio keeps playing; null elsewhere. */
    var tabs: (() -> Unit)? = null
    private var recentGrid: LinearLayout? = null
    /** Cabine: the last radios fill the card between the station and the keys. */
    var showRecents = false
    private var onAir: String? = null
    private lateinit var logo: ImageView
    private lateinit var name: TextView
    private lateinit var genre: TextView
    private lateinit var live: View
    private lateinit var strip: TextView
    /** The programme line of the large player; only shown when the radio names what airs now. */
    private var stripRow: View? = null
    private lateinit var stripLabel: TextView
    private lateinit var bars: LevelMeter
    private lateinit var play: ImageButton

    // The radio's own colours: white controls and a black play button by day, dark controls and mint by night.
    private val control get() = if (home.night) 0xFF26282B.toInt() else 0xC7FFFFFF.toInt()
    private val controlBorder get() = if (home.night) 0xFF3C3F44.toInt() else 0xB8D6CFC5.toInt()
    private val primary get() = if (home.night) 0xFF5FD8B6.toInt() else 0xFF16171A.toInt()
    private val onPrimary get() = if (home.night) 0xFF0E2A22.toInt() else Color.WHITE
    private val green get() = if (home.night) 0xFF5FD8B6.toInt() else 0xFF0E8A63.toInt()
    private val stripColor get() = if (home.night) 0xFF26282B.toInt() else 0xFFEEE9E2.toInt()

    fun view(): View = with(home) {
        column().apply {
            addView(row().apply {
                gravity = Gravity.TOP
                addView(column().apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    logo = ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
                    addView(logo, LinearLayout.LayoutParams(dp(96), dp(80)))
                    bars = LevelMeter(context, night)
                    addView(bars, LinearLayout.LayoutParams(dp(72), dp(22)).apply { topMargin = dp(6) })
                }, LinearLayout.LayoutParams(dp(100), -2))
                addView(column().apply {
                    // The station's name: two lines at most, a little smaller rather than cut; fixed height so the keys
                    // never move from one station to the next.
                    name = label("", 24, text, 700, condensed = true).apply {
                        maxLines = 2
                        ellipsize = android.text.TextUtils.TruncateAt.END
                        gravity = Gravity.CENTER_VERTICAL
                        setAutoSizeTextTypeUniformWithConfiguration(15, 24, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
                    }
                    genre = label("", 13, muted, 500).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
                    addView(name, LinearLayout.LayoutParams(-1, dp(62)))
                    addView(genre, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) })
                    live = row().apply {
                        gravity = Gravity.CENTER_VERTICAL
                        background = GradientDrawable().apply { cornerRadius = dp(4).toFloat(); setColor(0xFFC51D32.toInt()) }
                        setPadding(dp(7), 0, dp(8), 0)
                        addView(View(context).apply {
                            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.WHITE) }
                        }, LinearLayout.LayoutParams(dp(5), dp(5)).apply { marginEnd = dp(5) })
                        addView(label("LIVE", 12, Color.WHITE, 700).apply { letterSpacing = .06f })
                        contentDescription = "Radio en direct"
                    }
                    addView(row().apply {
                        gravity = Gravity.CENTER_VERTICAL
                        addView(live, LinearLayout.LayoutParams(-2, dp(22)))
                        addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
                        // Cabine: back to its tabs (Accueil, Radio, Lecteur, Applis), the radio still playing.
                        tabs?.let { back ->
                            addView(ImageButton(context).apply {
                                setImageResource(R.drawable.ic_home_apps)
                                imageTintList = ColorStateList.valueOf(text)
                                background = pressable(GradientDrawable().apply { cornerRadius = dp(10).toFloat(); setColor(stripColor) }, 10)
                                scaleType = ImageView.ScaleType.FIT_CENTER
                                setPadding(dp(7), dp(7), dp(7), dp(7))
                                contentDescription = "Onglets"
                                setOnClickListener { touch(this); back() }
                            }, LinearLayout.LayoutParams(dp(34), dp(34)))
                        }
                    }, LinearLayout.LayoutParams(-1, dp(34)).apply { topMargin = dp(6) })
                }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(10); topMargin = dp(4) })
            })
            val grid = column().takeIf { showRecents }
            recentGrid = grid
            addView(grid ?: View(context), LinearLayout.LayoutParams(-1, 0, 1f).apply {
                if (grid != null) { topMargin = dp(10); bottomMargin = dp(10) }
            })
            addView(row().apply {
                stripRow = this
                gravity = Gravity.CENTER_VERTICAL
                background = GradientDrawable().apply { cornerRadius = dp(10).toFloat(); setColor(stripColor) }
                setPadding(dp(6), 0, dp(10), 0)
                stripLabel = label("RADIO", 11, muted, 700)
                addView(stripLabel.apply {
                    gravity = Gravity.CENTER
                    letterSpacing = .06f
                    setPadding(dp(8), 0, dp(8), 0)
                    background = GradientDrawable().apply { cornerRadius = dp(6).toFloat(); setColor(home.tint(home.text, 0x14)) }
                }, LinearLayout.LayoutParams(-2, dp(24)))
                strip = label("", 13, text, 500).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
                addView(strip, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(10) })
            }, LinearLayout.LayoutParams(-1, dp(38)).apply { bottomMargin = dp(10) })
            addView(row().apply {
                gravity = Gravity.CENTER
                fun button(icon: Int, description: String, main: Boolean = false, action: () -> Unit) = ImageButton(context).apply {
                    setImageResource(icon)
                    imageTintList = ColorStateList.valueOf(if (main) onPrimary else text)
                    background = pressable(GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(if (main) primary else control)
                        setStroke(dp(1), if (main) primary else controlBorder)
                    }, 40)
                    contentDescription = description
                    setOnClickListener { action() }
                    RadioMotion.pressScale(this, .9f)
                }
                addView(button(R.drawable.ic_home_previous, "Station précédente") { command(PlaybackState.ACTION_SKIP_TO_PREVIOUS) },
                    LinearLayout.LayoutParams(dp(52), dp(52)))
                play = button(R.drawable.ic_home_play, "Écouter", main = true) { command(PlaybackState.ACTION_PLAY_PAUSE) }
                addView(play, LinearLayout.LayoutParams(dp(66), dp(66)).apply { marginStart = dp(14); marginEnd = dp(14) })
                addView(button(R.drawable.ic_home_next, "Station suivante") { command(PlaybackState.ACTION_SKIP_TO_NEXT) },
                    LinearLayout.LayoutParams(dp(52), dp(52)))
            }, LinearLayout.LayoutParams(-1, -2))
        }
    }

    /**
     * The same player for the Cabine's narrower card: the logo and the station side by side, LIVE with the level
     * meter, the programme strip, larger round keys, and the last six radios as logos under it (« Toutes » opens the
     * radio's stations).
     */
    fun cabinView(): View = with(home) {
        column().apply {
            addView(row().apply {
                gravity = Gravity.CENTER_VERTICAL
                logo = ImageView(context).apply {
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    setOnClickListener { home.openRadio() }
                    contentDescription = "Ouvrir la radio"
                }
                addView(logo, LinearLayout.LayoutParams(dp(78), dp(78)))
                addView(column().apply {
                    addView(caps("Radio Maroc", green))
                    // Fixed heights: a long or short station name never moves the keys or the recent radios. The name
                    // keeps one line and shrinks a little before it is cut.
                    name = label("", 19, text, 700, condensed = true).apply {
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.END
                        gravity = Gravity.CENTER_VERTICAL
                        setAutoSizeTextTypeUniformWithConfiguration(14, 19, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
                    }
                    genre = label("", 12, muted, 500).apply {
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.END
                        gravity = Gravity.CENTER_VERTICAL
                    }
                    addView(name, LinearLayout.LayoutParams(-1, dp(26)).apply { topMargin = dp(2) })
                    addView(genre, LinearLayout.LayoutParams(-1, dp(16)))
                    addView(row().apply {
                        gravity = Gravity.CENTER_VERTICAL
                        live = liveBadge()
                        addView(live, LinearLayout.LayoutParams(-2, dp(20)))
                        bars = LevelMeter(context, night)
                        addView(bars, LinearLayout.LayoutParams(dp(56), dp(18)).apply { marginStart = dp(8) })
                    }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(5) })
                }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(10) })
            })
            addView(stripView(), LinearLayout.LayoutParams(-1, dp(32)).apply { topMargin = dp(8) })
            addView(controls(46, 60, 10), LinearLayout.LayoutParams(-1, dp(62)).apply { topMargin = dp(8) })
            addView(row().apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(caps("Dernières radios", muted), LinearLayout.LayoutParams(0, -2, 1f))
                addView(label("Toutes  ›", 12, green, 700).apply {
                    gravity = Gravity.CENTER
                    setPadding(dp(10), 0, dp(4), 0)
                    background = pressable(null, 12)
                    contentDescription = "Toutes les stations"
                    setOnClickListener { touch(this); browse() }
                }, LinearLayout.LayoutParams(-2, dp(30)))
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
            recentGrid = column()
            addView(recentGrid, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(2) })
            renderRecents()
        }
    }

    private fun liveBadge(): View = with(home) {
        row().apply {
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply { cornerRadius = dp(4).toFloat(); setColor(0xFFC51D32.toInt()) }
            setPadding(dp(7), 0, dp(8), 0)
            addView(View(context).apply {
                background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.WHITE) }
            }, LinearLayout.LayoutParams(dp(5), dp(5)).apply { marginEnd = dp(5) })
            addView(label("LIVE", 11, Color.WHITE, 700).apply { letterSpacing = .06f })
            contentDescription = "Radio en direct"
        }
    }

    private fun stripView(): View = with(home) {
        row().apply {
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply { cornerRadius = dp(10).toFloat(); setColor(stripColor) }
            setPadding(dp(6), 0, dp(10), 0)
            stripLabel = label("RADIO", 10, muted, 700)
            addView(stripLabel.apply {
                gravity = Gravity.CENTER
                letterSpacing = .06f
                setPadding(dp(7), 0, dp(7), 0)
                background = GradientDrawable().apply { cornerRadius = dp(6).toFloat(); setColor(home.tint(home.text, 0x14)) }
            }, LinearLayout.LayoutParams(-2, dp(22)))
            strip = label("", 12, text, 500).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
            addView(strip, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(8) })
        }
    }

    /** Previous, play in a large filled circle, next; each key a little bounce and a tick under the finger. */
    private fun controls(side: Int, main: Int, gap: Int): View = with(home) {
        row().apply {
            gravity = Gravity.CENTER
            fun button(icon: Int, description: String, primaryKey: Boolean = false, action: () -> Unit) = ImageButton(context).apply {
                setImageResource(icon)
                imageTintList = ColorStateList.valueOf(if (primaryKey) onPrimary else text)
                scaleType = ImageView.ScaleType.FIT_CENTER
                val inset = dp(if (primaryKey) 16 else 12)
                setPadding(inset, inset, inset, inset)
                background = pressable(GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(if (primaryKey) primary else control)
                    setStroke(dp(1), if (primaryKey) primary else controlBorder)
                }, 40)
                elevation = dp(if (primaryKey) 4 else 1).toFloat()
                contentDescription = description
                setOnClickListener { touch(this); action() }
                RadioMotion.pressScale(this, .88f)
            }
            addView(button(R.drawable.ic_home_previous, "Station précédente") { command(PlaybackState.ACTION_SKIP_TO_PREVIOUS) },
                LinearLayout.LayoutParams(dp(side), dp(side)))
            play = button(R.drawable.ic_home_play, "Écouter", primaryKey = true) { command(PlaybackState.ACTION_PLAY_PAUSE) }
            addView(play, LinearLayout.LayoutParams(dp(main), dp(main)).apply { marginStart = dp(gap * 2); marginEnd = dp(gap * 2) })
            addView(button(R.drawable.ic_home_next, "Station suivante") { command(PlaybackState.ACTION_SKIP_TO_NEXT) },
                LinearLayout.LayoutParams(dp(side), dp(side)))
        }
    }

    private fun touch(view: View) = view.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)

    /** The last six radios, three by two; the one on air ringed. Empty places stay soft squares. */
    fun renderRecents() {
        val grid = recentGrid ?: return
        grid.removeAllViews()
        val items = recents().take(6)
        // No radio heard yet: no squares.
        grid.visibility = if (items.isEmpty()) View.INVISIBLE else View.VISIBLE
        (0 until 6).chunked(3).forEachIndexed { line, indexes ->
            grid.addView(home.row().apply {
                indexes.forEachIndexed { column, index ->
                    val item = items.getOrNull(index)
                    val playing = item != null && RadioBrowser.key(item.mediaId) == onAir && onAir != null
                    addView(FrameLayout(context).apply {
                        addView(object : FrameLayout(context) {
                            override fun onMeasure(widthSpec: Int, heightSpec: Int) {
                                val size = minOf(MeasureSpec.getSize(widthSpec), MeasureSpec.getSize(heightSpec))
                                val exact = MeasureSpec.makeMeasureSpec(size, MeasureSpec.EXACTLY)
                                super.onMeasure(exact, exact)
                            }
                        }.apply {
                            background = GradientDrawable().apply {
                                cornerRadius = home.dp(10).toFloat()
                                setColor(if (home.night) 0xFF23262C.toInt() else Color.WHITE)
                                setStroke(home.dp(if (playing) 2 else 1), if (playing) green else home.tint(home.text, 0x1F))
                            }
                            setPadding(home.dp(4), home.dp(4), home.dp(4), home.dp(4))
                            val bitmap = item?.let(cover)
                            if (bitmap != null) addView(ImageView(context).apply {
                                scaleType = ImageView.ScaleType.FIT_CENTER
                                setImageBitmap(bitmap)
                            }, FrameLayout.LayoutParams(-1, -1))
                            else addView(home.label(if (item == null) "♪" else item.title.take(2).uppercase(), 13,
                                home.tint(home.muted, 0x99), 700).apply { gravity = Gravity.CENTER }, FrameLayout.LayoutParams(-1, -1))
                            if (item != null) {
                                contentDescription = if (playing) "${item.title}, en lecture" else "Écouter ${item.title}"
                                setOnClickListener { touch(this); playRecent(item) }
                                RadioMotion.pressScale(this, .92f)
                            }
                        }, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
                        // A place not yet used stays empty, keeping the others where they are.
                        if (showRecents && item == null) visibility = View.INVISIBLE
                    }, LinearLayout.LayoutParams(0, -1, 1f).apply { if (column < 2) marginEnd = home.dp(6) })
                }
            }, LinearLayout.LayoutParams(-1, 0, 1f).apply { if (line > 0) topMargin = home.dp(6) })
        }
    }

    fun bind(state: MediaState) {
        if (!::name.isInitialized) return
        val air = RadioBrowser.key(state.mediaId).takeIf { state.playing }
        if (air != onAir) { onAir = air; renderRecents() }
        logo.setImageBitmap(state.artwork)
        // The radio names a station's current programme as the title and the station under it; here the station
        // stays large and the programme moves to the guide line below.
        val programme = state.programme
        val programmeIsTitle = programme != null && programme.equals(state.title, ignoreCase = true)
        val station = if (programmeIsTitle) state.subtitle?.takeIf { it.isNotBlank() } else state.title
        val detail = if (programmeIsTitle) null else state.subtitle
        name.text = station ?: state.title ?: "Radio Maroc & Coran"
        genre.text = detail.orEmpty()
        genre.visibility = if (detail.isNullOrBlank()) View.INVISIBLE else View.VISIBLE
        // The programme guide like in the radio: what airs now and its hours; the station otherwise.
        val hours = state.programmeHours?.let(::clock)
        stripLabel.text = hours ?: if (programme != null) "EN DIRECT" else "RADIO"
        stripLabel.setTextColor(if (programme != null) green else home.muted)
        strip.text = programme ?: listOfNotNull(state.title, state.subtitle?.takeIf { it.isNotBlank() }).joinToString(" · ")
        // Without a programme the line would only repeat the station and its genre, already shown above it.
        // Cabine: its place goes to the logos of the last radios, which are easier to touch larger.
        stripRow?.visibility = if (programme != null) View.VISIBLE else if (showRecents) View.GONE else View.INVISIBLE
        strip.contentDescription = programme?.let { listOfNotNull("Émission en cours : $it", hours?.let { h -> "de $h" }).joinToString(" ") }
        // A recitation has a length: it is not a live radio.
        live.visibility = if (state.playing && state.durationMs <= 0) View.VISIBLE else View.INVISIBLE
        bars.visibility = if (state.playing) View.VISIBLE else View.INVISIBLE
        bars.playing = state.playing
        play.setImageResource(if (state.playing) R.drawable.ic_home_pause else R.drawable.ic_home_play)
        play.contentDescription = if (state.playing) "Pause" else "Écouter"
    }

    /** « 19H03 - 20H00 » from SNRT's guide as « 19:03–20:00 ». */
    private fun clock(hours: String) = hours.trim().replace(Regex("""(\d{1,2})\s*[Hh:]\s*(\d{2})"""), "$1:$2")
        .replace(Regex("""\s*-\s*"""), "–").takeIf { it.isNotBlank() }
}

package dev.homescreenreader

import android.app.Instrumentation
import android.view.*
import android.widget.*
import android.os.SystemClock
import android.graphics.*
import java.io.File

internal fun captureTv(v:View,name:String) {
    check(v.width>0 && v.height>0) { "No drawable surface for $name" }
    val width=if(v.width>v.height) 960 else 480
    val b=Bitmap.createBitmap(width,width*v.height/v.width,Bitmap.Config.ARGB_8888)
    val g=Canvas(b)
    g.scale(width.toFloat()/v.width,width.toFloat()/v.width)
    v.draw(g)
    File(v.context.cacheDir,"qa-stick-$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG,100,it) }
    b.recycle()
}

internal class StickRoutes(private val r:Instrumentation,private val report:(String)->Unit) {
    fun run(focusOnly:Boolean=false) {
        check(BuildConfig.TV_BUILD && android.os.Build.MODEL=="AFTMA08C15")
        val c=r.targetContext
        val a=r.startActivitySync(c.packageManager.getLeanbackLaunchIntentForPackage(c.packageName)) as MainActivity
        fun ui(f:()->Unit) {
            var e:Throwable?=null
            r.runOnMainSync { try { f() } catch(t:Throwable) { e=t } }
            e?.let { throw it }
        }
        val root=a.window.decorView
        fun nodes(v:View):List<View> = if (v.visibility!=View.VISIBLE) emptyList() else listOf(v)+if(v is ViewGroup)(0 until v.childCount).flatMap{nodes(v.getChildAt(it))} else emptyList()
        fun await(label:String,predicate:()->Boolean) {
            val t=SystemClock.elapsedRealtime()+45000
            while(true) {
                var ready=false
                ui { ready=predicate() }
                if(ready)return
                check(SystemClock.elapsedRealtime()<t) { label }
                SystemClock.sleep(250)
            }
        }
        fun browser() = android.view.inspector.WindowInspector.getGlobalWindowViews().lastOrNull {
            it !== root && it.findViewWithTag<View>("tv-seasons") != null
        }
        fun tiles()=nodes(root).filter { it.tag?.toString()?.startsWith("title:")==true && it.width>0 }
        fun shot(name:String) {
            SystemClock.sleep(1500)
            ui {
                val buttons=nodes(root).filter { it.isClickable && it.isEnabled && it.getGlobalVisibleRect(Rect()) }
                val unfocusable = buttons.count { !it.isFocusable }
                report(name+" controls="+buttons.size+" nonfocusable="+unfocusable)
                if (!focusOnly) captureTv(root,name)
                check(unfocusable == 0) { "$name has $unfocusable clickable controls that are not focusable on TV" }
            }
        }
        try {
            if (!focusOnly) ui {
                val screens = a.videoScreens
                val sample = VideoClient.Summary("fixture","movie","Fixture","",0,100000,"",null,null,null,null,null,false,31000,31)
                val page = VideoClient.Browse("Test",emptyList(),emptyList(),emptyList(),listOf(sample),emptyList())
                val client = VideoClient("https://127.0.0.1","unused","fixture")
                fun method(name: String) = screens.javaClass.declaredMethods.single { it.name == name }.apply { isAccessible = true }
                fun key(viewer: Long) = method("watchingKey").invoke(screens,client,viewer,page,sample) as String
                fun hidden(viewer: Long, item: VideoClient.Summary = sample) = method("isHidden").invoke(screens,key(viewer),item) as Boolean
                fun change(restore: Boolean) { method("changeWatching").invoke(screens,key(71L),sample,restore) }
                try {
                    change(false)
                    check(hidden(71) && !hidden(72))
                    change(true)
                    check(!hidden(71))
                    change(false)
                    check(!hidden(71,sample.copy(positionMs=35000)) && !hidden(71))
                } finally { c.getSharedPreferences("tv-continue-hidden",0).edit().remove(key(71)).apply() }
                report("PASS isolated Keep Watching removal, profile separation, restore and progress change")
            }
            await("featured"){root.findViewWithTag<View>("feature-actions")?.width?.let{it>0}==true}
            ui {
                val bar=root.findViewWithTag<View>("tv-navigation")
                val labels=nodes(bar).filterIsInstance<TextView>().filter { it.isClickable }
                check(labels.size>=6)
                labels.zipWithNext().forEach { (l,b) ->
                    check(l.requestFocus())
                    check(l.focusSearch(View.FOCUS_RIGHT)===b) { "right from "+l.text }
                    check(b.focusSearch(View.FOCUS_LEFT)===l) { "left from "+b.text }
                }
                val row=root.findViewWithTag<ViewGroup>("feature-actions")
                check(row.getChildAt(0).requestFocus())
                check(row.getChildAt(0).focusSearch(View.FOCUS_RIGHT)===row.getChildAt(1))
                check(row.getChildAt(0).focusSearch(View.FOCUS_DOWN)!=null)
                report("PASS header left/right, hero right/down")
            }
            shot("home")
            for (route in listOf("watchMovies","watchTv")) {
                ui { a.open(route) }
                shot(route+"Start")
                fun grid() = nodes(root).filterIsInstance<BrowseGrid>().first()
                await(route) { tiles().size>=5 }
                if (route=="watchTv") {
                    await("show indexed") { grid().indexOf { it.contains("Initial D") } >= 0 }
                    ui { grid().jumpTo(grid().indexOf { it.contains("Initial D") }) }
                    await("show visible") { tiles().any { it.contentDescription.toString().contains("Initial D") && it.hasFocus() } }
                }
                var tag=""
                ui {
                    val items=tiles()
                    val search = nodes(root).filterIsInstance<EditText>().first()
                    check(!search.showSoftInputOnFocus && search.requestFocus())
                    val tile=if (route=="watchTv") items.first { it.contentDescription.toString().contains("Initial D") } else items[2]
                    check(tile.requestFocus())
                    if (route=="watchMovies") {
                        check(tile.focusSearch(View.FOCUS_LEFT)===items[1] && tile.focusSearch(View.FOCUS_RIGHT)===items[3])
                        check(tile.focusSearch(View.FOCUS_DOWN) in items)
                    }
                    tag=tile.tag.toString()
                }
                shot(route)
                ui {
                    val card = a.currentFocus as ViewGroup
                    val poster = card.getChildAt(0)
                    check(card.foreground == null && poster.foreground != null) { "poster outline" }
                }
                ui { check(a.currentFocus?.tag == tag && a.currentFocus!!.callOnClick()) }
                await("detail") { root.findViewWithTag<View>("tv-detail-actions")!=null }
                shot(route+"Detail")
                ui {
                    if (route=="watchTv") {
                        val button = root.findViewWithTag<View>("tv-episodes")
                        check(button.requestFocus() && button.callOnClick())
                    } else {
                        val cast=nodes(root).filter { it.tag=="cast" }
                        if (cast.size>1) {
                            check(cast.first().requestFocus() && cast.first().focusSearch(View.FOCUS_RIGHT)===cast[1])
                            report("PASS cast focus")
                        }
                    }
                }
                if (route=="watchTv") {
                    await("first season") { browser()?.let { b -> nodes(b).any { it.tag?.toString()?.startsWith("episode:") == true } } == true }
                    ui {
                        val seasons = browser()!!.findViewWithTag<ViewGroup>("tv-seasons")
                        check(seasons.childCount > 1 && seasons.getChildAt(1).callOnClick())
                    }
                    await("second season"){ browser()?.let { b -> nodes(b).any { it.tag=="episode:2" && it.hasFocus() } } == true }
                    SystemClock.sleep(1500)
                    ui {
                        val b = browser()!!
                        val eps = nodes(b).filter { it.tag=="episode:2" }
                        val active = b.findViewWithTag<ViewGroup>("tv-seasons").getChildAt(1)
                        check(eps.first().focusSearch(View.FOCUS_LEFT) === active)
                        check(eps.first().focusSearch(View.FOCUS_DOWN) === eps[1])
                        if (!focusOnly) captureTv(b,"season2")
                        if (!focusOnly && eps[0].isLongClickable) check(eps[0].performLongClick() && eps[0].hasFocus())
                    }
                    SystemClock.sleep(1300)
                    ui {
                        val b = browser()!!
                        if (!focusOnly) captureTv(b,"revealed")
                        a.videoScreens.closeTvEpisodes()
                    }
                    await("return to Episodes") { browser()==null && a.currentFocus?.tag=="tv-episodes" }
                    report("PASS episode focus, season switch and return")
                }
                ui { a.onBackPressedDispatcher.onBackPressed() }
                await("restore "+route) { a.currentFocus?.tag==tag }
                report("PASS grid "+route+" and Back to same title")
                if (route=="watchMovies") {
                    ui { grid().jumpTo(34) }
                    await("deep scroll") { grid().focusedIndex == 34 && a.currentFocus?.getGlobalVisibleRect(Rect()) == true }
                    ui {
                        val tile=checkNotNull(a.currentFocus)
                        tag=tile.tag.toString()
                        check(tile.requestFocus() && tile.callOnClick())
                    }
                    await("second detail"){root.findViewWithTag<View>("tv-detail-actions")!=null}
                    ui { a.onBackPressedDispatcher.onBackPressed() }
                    await("page two focus"){a.currentFocus?.tag==tag && a.currentFocus?.getGlobalVisibleRect(Rect())==true}
                    shot("page2")
                    report("PASS page two visible focus restored")
                }
            }
            ui { a.open("watchHome") }
            await("home") {root.findViewWithTag<View>("feature-actions")!=null}
            if (focusOnly) return
            ui { a.videoScreens.tvDiscover() }
            fun titles() = nodes(root).filter { it.tag?.toString()?.startsWith("discover-card:") == true }
            fun keyboard() = android.view.inspector.WindowInspector.getGlobalWindowViews().lastOrNull {
                it.findViewWithTag<View>("discover-keyboard") != null
            }
            await("Discover input") { root.findViewWithTag<View>("discover-search")?.width?.let{it>0} == true }
            ui {
                val search = root.findViewWithTag<View>("discover-search")
                check(search.requestFocus() && search.performClick())
            }
            await("on-screen keyboard") { keyboard()?.width?.let{it>0} == true }
            SystemClock.sleep(500)
            ui {
                val board = keyboard()!!
                val keyA = board.findViewWithTag<View>("key:A")
                check(keyA.hasFocus() && keyA.focusSearch(View.FOCUS_RIGHT)?.tag == "key:B")
                fun select(key: String) {
                    val button = board.findViewWithTag<View>("key:" + key)
                    check(button.requestFocus() && button.performClick())
                }
                select("A"); select("Space"); select("1"); select("Delete")
                val field = board.findViewWithTag<EditText>("discover-query")
                check(field.text.toString()=="a ")
                select("Clear")
                "INITIAL".forEach { select(it.toString()) }
                select("Space"); select("D")
                check(field.text.toString()=="initial d")
            }
            SystemClock.sleep(300)
            ui {
                val b = keyboard()!!
                captureTv(b,"discoverKeyboard")
                check(b.findViewWithTag<View>("key:Search").performClick())
            }
            await("search matches") { keyboard()==null && titles().any { it.contentDescription.toString().startsWith("Initial D,") } }
            shot("discoverResults")
            ui { check(nodes(root).filterIsInstance<TextView>().first { it.text.toString()=="Clear" }.performClick()) }
            await("Discover categories") { nodes(root).count { it.tag=="discover-heading" } >= 5 }
            shot("discover")
            ui {
                val labels = nodes(root).filter { it.tag=="discover-heading" }.map { (it as TextView).text.toString() }
                report("PASS keyboard, edit, search, clear and shelves " + labels.joinToString(", "))
                check(labels.first() == "Recently released on digital")
                val digital = titles().filter { it.tag.toString().startsWith("discover-card:Recently released on digital:") }
                check(digital.isNotEmpty() && digital.all {
                    it.tag.toString().contains(":movie:") && it.contentDescription.toString().endsWith("Digital")
                })
                report("PASS digital movies " + digital.size)
                check(labels.contains("Popular TV shows") && labels.contains("Highly rated movies"))
                val first = titles().first()
                check(first.requestFocus() && first.focusSearch(View.FOCUS_RIGHT)===titles()[1])
                check(root.findViewWithTag<View>("discover-movie").performClick())
            }
            await("Movie shelves") { titles().size > 10 && titles().all { it.tag.toString().contains(":movie:") } }
            shot("discoverMovies")
            ui {
                val item = titles().first()
                check(item.requestFocus() && item.performClick())
            }
            await("open poster") { a.routeNow()?.startsWith("watchDetail") == true || a.routeNow()=="watchDiscoverItem" }
            ui { a.onBackPressedDispatcher.onBackPressed() }
            await("Discover focus restored") { a.currentFocus in titles() }
            report("PASS movies filter and return from title")
            ui { check(root.findViewWithTag<View>("discover-local").performClick()) }
            await("watch now") { nodes(root).none { it is TextView && it.text=="Recently released on digital" } && titles().size>5 && titles().all { it.contentDescription.toString().contains("In library") } }
            shot("discoverLocal")
            ui { check(titles().first().performClick()) }
            await("local title") { a.routeNow()?.startsWith("watchDetail:")==true && root.findViewWithTag<View>("tv-detail-actions")!=null }
            report("PASS Watch now only shows library titles and opens local detail")

            ui { a.open("watchRequests") }
            shot("requests")
            ui { a.videoScreens.tvList() }
            shot("list")
            ui { a.open("watchCollections") }
            shot("collections")
            // Render the real picker with fake profiles. No selection request or PIN submission.
            ui {
                val host = a.screen("")
                val picker = a.videoScreens.javaClass.declaredMethods.single { it.name=="chooseViewer" }
                picker.isAccessible = true
                picker.invoke(a.videoScreens,host,VideoClient("https://127.0.0.1","unused","fixture"),
                    VideoClient.Household(0,false,listOf(VideoClient.Viewer(1,"Guest",false),VideoClient.Viewer(2,"Viewer",true))))
            }
            shot("picker")
            ui {
                check(nodes(root).filterIsInstance<TextView>().first { it.text.contains("PIN required") }.performClick())
                val pin = a.currentFocus as EditText
                check(pin.text.isEmpty() && !pin.isSaveEnabled && !pin.showSoftInputOnFocus)
            }
            shot("pin")
            ui { a.open("library") }
            shot("library")
            ui { a.open("settings") }
            shot("settings")
            ui { check(nodes(root).first { it.contentDescription?.startsWith("Viewing preferences,")==true }.performClick()) }
            await("preferences") { android.view.inspector.WindowInspector.getGlobalWindowViews().any { it!==root && it.width>0 } }
            SystemClock.sleep(600)
            ui { captureTv(android.view.inspector.WindowInspector.getGlobalWindowViews().last { it!==root && it.width>0 },"preferences") }
        } catch(t:Throwable) { shot("failure"); throw t } finally { ui { a.finish() } }
    }
}
package inc.`fun`.joyride

import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Rect
import android.os.SystemClock
import android.service.quicksettings.TileService
import android.text.Spanned
import android.text.method.LinkMovementMethod
import android.text.style.CharacterStyle
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ListView
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import inc.`fun`.joyride.art.HomeView
import inc.`fun`.joyride.art.SetupView
import inc.`fun`.joyride.art.WelcomeView
import inc.`fun`.joyride.art.dp
import inc.`fun`.joyride.skydive.SkydiveWindows
import org.junit.Assert.*
import org.junit.Assume.assumeFalse
import org.junit.Test

class SetupTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val setup = context.getSharedPreferences("setup", Context.MODE_PRIVATE)
    private val account = context.getSharedPreferences("account", Context.MODE_PRIVATE)

    // Simulate only the presence of an account. No browser, network, access grant or projection.
    private fun withSetup(welcomed: Boolean, signedIn: Boolean, finished: Boolean = false, body: () -> Unit) {
        assumeFalse(account.contains("session"))
        val saved = setup.all
        try {
            setup.edit().putBoolean("welcomed", welcomed).putBoolean("finished", finished).commit()
            if (signedIn) account.edit().putString("session", "test-only").commit()
            body()
        } finally {
            if (account.getString("session", null) == "test-only") account.edit().remove("session").commit()
            val editor = setup.edit()
            for (key in listOf("welcomed", "finished", "widget_offer")) {
                editor.remove(key)
                (saved[key] as? Boolean)?.let { editor.putBoolean(key, it) }
            }
            editor.commit()
        }
    }

    private fun View.descendants(): Sequence<View> = sequence {
        yield(this@descendants)
        if (this@descendants is ViewGroup) {
            for (i in 0 until childCount) yieldAll(getChildAt(i).descendants())
        }
    }

    private fun MainActivity.controls() = window.decorView.descendants().filter { it.isShown }
    private fun MainActivity.button(name: String) = controls().filterIsInstance<Button>().single { it.text == name }
    private fun ActivityScenario<MainActivity>.awaitText(text: String) {
        val deadline = SystemClock.uptimeMillis() + 4000
        while (SystemClock.uptimeMillis() < deadline) {
            var found = false
            onActivity { a -> found = a.controls().filterIsInstance<TextView>().any { it.text.toString() == text } }
            if (found) return
            SystemClock.sleep(40)
        }
        fail("Never saw $text")
    }

    @Test fun bottomButtonsAndCaptionBaselinesMatchAcrossPages() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val width = context.dp(412)
            val height = context.dp(860)
            fun ViewGroup.footer(label: String): Rect {
                measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                layout(0, 0, width, height)
                val view = descendants().filterIsInstance<TextView>().single { it.text.toString() == label }
                val lastBaseline = view.baseline + view.layout.getLineBaseline(view.lineCount - 1) -
                    view.layout.getLineBaseline(0)
                return Rect(0, lastBaseline, view.width, view.height).also { offsetDescendantRectToMyCoords(view, it) }
            }
            val welcome = WelcomeView(context, false) {}
            val signIn = SetupView(context, false, {}, {}, {}).apply { show("ChatGPT", "", "Sign in with ChatGPT") }
            val access = SetupView(context, true, {}, {}, {}).apply { show("Apps", "", "Enable app access", true) }
            val home = HomeView(context, {}, {}, {})
            val next = welcome.footer("Next")
            assertEquals(height - context.dp(24), next.bottom)
            assertEquals(next, signIn.footer("Sign in with ChatGPT"))
            assertEquals(next, access.footer("Skip for now"))
            assertEquals(welcome.footer("Drag the blue dot to open the package").top,
                home.footer(context.getString(R.string.home_credit)).top)
        }
    }

    @Test fun homeCreditLinksOnlyFunIncToItsProfile() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            var opened: Intent? = null
            val host = object : ContextWrapper(context) {
                override fun startActivity(intent: Intent) { opened = intent }
            }
            val credit = HomeView(host, {}, {}, {}).descendants().filterIsInstance<TextView>()
                .single { it.text.toString() == "An experiment by fun.inc\nNot affiliated with OpenAI" }
            val text = credit.text as Spanned
            val link = credit.urls.single()
            assertEquals("fun.inc", text.toString().substring(text.getSpanStart(link), text.getSpanEnd(link)))
            assertTrue(credit.movementMethod is LinkMovementMethod)
            link.onClick(credit)
            assertEquals(Intent.ACTION_VIEW, opened?.action)
            assertEquals("https://x.com/fundotinc", opened?.dataString)
        }
    }

    @Test fun openingThePackageSurvivesRecreationAndRequiresSignIn() = withSetup(false, false) {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { a ->
                val pouch = a.controls().single { it.contentDescription == "Open the foil pouch to meet Joy" }
                assertTrue(pouch.performClick())
            }
            scenario.recreate()
            scenario.awaitText("Hi, I'm Joy.")
            val sentence = "You can ask me to do anything on your phone and I can do it really, really fast."
            scenario.awaitText(sentence)
            scenario.onActivity { a ->
                val text = a.controls().filterIsInstance<TextView>().single { it.text.toString() == sentence }.text as Spanned
                val glow = text.getSpans(0, text.length, CharacterStyle::class.java).single()
                assertEquals(sentence.indexOf("really"), text.getSpanStart(glow))
                assertEquals(sentence.length, text.getSpanEnd(glow))
                a.button("Next").performClick()
                // The sign-in page enters immediately instead of waiting for another GL animation.
                assertTrue(a.button("Sign in with ChatGPT").isShown)
            }
            scenario.awaitText("I'm powered by ChatGPT")
            scenario.awaitText("While in use, Joyride shares microphone and screen input with ChatGPT.")
            scenario.awaitText("Sign in with ChatGPT")
            scenario.awaitText("Use Custom API / OpenRouter")
            scenario.onActivity { a ->
                val signIn = a.controls().filterIsInstance<SetupView>().single()
                assertEquals(2, signIn.descendants().filterIsInstance<Button>().count { it.isShown })
                a.controls().single { it.contentDescription == "Back" }.performClick()
                assertTrue(a.button("Next").isShown)
            }
        }
    }

    @Test fun deniedSessionReplacesStartOnHomeAcrossRotation() = withSetup(true, true, true) {
        // Session startup has already sent the activity to the background.
        InstrumentationRegistry.getInstrumentation().runOnMainSync { MainActivity.skydiveDenied() }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            fun checkHome() = scenario.onActivity { activity ->
                val home = activity.window.decorView.descendants().filterIsInstance<HomeView>().single()
                val texts = home.descendants().filterIsInstance<TextView>().map { it.text.toString() }.toList()
                assertTrue(context.getString(R.string.skydive_access_title) in texts)
                assertTrue(context.getString(R.string.switch_account) in texts)
                assertTrue("Join our Discord" in texts)
                assertFalse("Back to home" in texts)
                assertTrue(home.descendants().none { it is Button && it.text == "Start" && it.parent is View &&
                    (it.parent as View).visibility == View.VISIBLE })
            }
            checkHome()
            scenario.recreate()
            checkHome()
            assertEquals("test-only", account.getString("session", null))
        }
    }

    @Test fun skipPersistsAndStartCanRecoverAccess() = withSetup(true, true) {
        assumeFalse(SkydiveWindows.instance != null)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.awaitText("I can use any app you ask me to")
            scenario.awaitText("Turn on Joyride Controls to let Joy use any apps you have installed.")
            scenario.onActivity { it.button("Skip for now").performClick() }
            scenario.awaitText("Start")
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { a ->
                assertTrue(setup.getBoolean("finished", false))
                assertEquals(1, a.controls().filterIsInstance<Button>().count())
                assertTrue(a.controls().none { it is EditText })
                val start = a.button("Start")
                assertEquals("Start Joyride with voice", start.contentDescription)
                assertTrue(start.isLongClickable)
                start.performClick()
                assertTrue(a.button("Enable app access").isEnabled)
                a.button("Skip for now").performClick()
                assertTrue(a.button("Start").isEnabled)
            }
        }
    }

    @Test fun bothShortcutsOpenTheSameMenuBelowMoreOptions() = withSetup(true, true, true) {
        for (longPress in listOf(false, true)) {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { a ->
                    val anchor = a.controls().single { it.contentDescription == "More options" }
                    if (longPress) assertTrue(a.button("Start").performLongClick())
                    else assertTrue(anchor.performClick())
                }
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                scenario.onActivity { a ->
                    val list = WindowInspector.getGlobalWindowViews().asSequence()
                        .flatMap { it.descendants() }.filterIsInstance<ListView>().single { it.isShown }
                    val labels = (0 until list.count).map { (list.getItemAtPosition(it) as MenuItem).title }
                    assertEquals(listOf("Add Widget to Home", "Add to Quick Settings", "Custom API & Model", "Replay setup", "Sign out"), labels)
                    val anchor = a.controls().single { it.contentDescription == "More options" }
                    val buttonPosition = IntArray(2).also(anchor::getLocationOnScreen)
                    val menuPosition = IntArray(2).also(list::getLocationOnScreen)
                    val gap = menuPosition[1] - buttonPosition[1] - anchor.height
                    assertTrue("Gap below the options button was $gap px", gap in 0..a.dp(16))
                    val replay = labels.indexOf("Replay setup")
                    assertTrue(list.performItemClick(list.getChildAt(replay), replay, list.getItemIdAtPosition(replay)))
                    assertFalse("The popup should close immediately", list.isAttachedToWindow)
                }
                scenario.onActivity { a -> assertTrue(a.controls().any { it is WelcomeView }) }
            }
        }
    }

    @Test fun widgetOfferAppearsAtMostOnceAndSkipsExistingWidgets() = withSetup(true, true, true) {
        setup.edit().remove("widget_offer").commit()
        val manager = AppWidgetManager.getInstance(context)
        val provider = android.content.ComponentName(context, StartWidget::class.java)
        assertFalse(StartWidget.takeOffer(context, setup))
        StartWidget.sessionCompleted(context)
        assertEquals(manager.isRequestPinAppWidgetSupported && manager.getAppWidgetIds(provider).isEmpty(),
            StartWidget.takeOffer(context, setup))
        StartWidget.sessionCompleted(context)
        assertFalse(StartWidget.takeOffer(context, setup))
    }

    @Test fun quickSettingsTileIsDiscoverableAndSystemProtected() {
        val query = Intent(TileService.ACTION_QS_TILE).setPackage(context.packageName)
        val service = context.packageManager.queryIntentServices(query, PackageManager.GET_META_DATA).single().serviceInfo
        assertTrue(service.metaData.getBoolean(TileService.META_DATA_TOGGLEABLE_TILE))
        assertEquals(StartTile::class.java.name, service.name)
        assertTrue(service.exported)
        assertEquals(android.Manifest.permission.BIND_QUICK_SETTINGS_TILE, service.permission)
        val start = StartWidget.startIntent(context)
        assertTrue(start.isActivity)
        assertTrue(start.isImmutable)
    }

    @Test fun liveWidgetIsInvisibleAndInertUntilJoyReturns() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val idle = StartWidget.views(context, live = false)
            val live = StartWidget.views(context, live = true)
            val widget = idle.apply(context, FrameLayout(context))
            fun checkIdle() {
                assertEquals(View.VISIBLE, widget.visibility)
                assertEquals("Start Joyride", widget.contentDescription)
                assertTrue(widget.hasOnClickListeners())
            }
            checkIdle()
            live.reapply(context, widget)
            assertEquals(View.INVISIBLE, widget.visibility)
            assertNull(widget.contentDescription)
            assertFalse(widget.hasOnClickListeners())
            assertFalse(widget.performClick())
            idle.reapply(context, widget)
            checkIdle()
        }
    }

    @Test fun widgetRequestsOneCellAndUsesTheSameAccessGate() = withSetup(true, true, true) {
        assumeFalse(SkydiveWindows.instance != null)
        val provider = AppWidgetManager.getInstance(context).installedProviders
            .single { it.provider.packageName == context.packageName }
        assertEquals("Joyride", context.applicationInfo.loadLabel(context.packageManager).toString())
        assertEquals("Start Joyride", provider.loadLabel(context.packageManager))
        assertEquals("Start a voice session with Joy.", provider.loadDescription(context).toString())
        assertEquals(1, provider.targetCellWidth)
        assertEquals(1, provider.targetCellHeight)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { a ->
                val widget = StartWidget.views(a, live = true).apply(a, FrameLayout(a))
                assertFalse(widget.performClick())
                StartWidget.views(a).reapply(a, widget)
                assertTrue(widget.performClick())
            }
            scenario.awaitText("Enable app access")
            scenario.onActivity { it.button("Skip for now").performClick() }
            scenario.recreate()
            scenario.onActivity { assertTrue(it.button("Start").isEnabled) }
        }
    }
}

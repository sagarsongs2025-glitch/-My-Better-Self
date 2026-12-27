package com.example.ui.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.AppDatabase
import com.example.data.BackupSerializer
import com.example.data.DailyEntry
import com.example.data.DayScore
import com.example.data.JournalRepository
import com.example.data.ReminderSlot
import com.example.data.SettingsRepository
import com.example.data.UserSettings
import com.example.data.calculateScore
import com.example.reminders.ReminderScheduler
import com.example.ui.theme.ThemeMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

enum class MainTab { HOME, TRACK, DIARY, PROGRESS, SETTINGS }
enum class TrackSubTab { LOA, FEAR, MIND, LEARN, GRAT }

data class ChartPoint(val label: String, val date: String, val score: Int)
data class MonthSummary(val monthKey: String, val averageScore: Int, val activeDays: Int, val catAverages: List<Float>)

data class MainUiState(
    val activeTab: MainTab = MainTab.HOME,
    val activeTrackTab: TrackSubTab = TrackSubTab.LOA,
    val activeDate: String = todayDateString(),
    val calendarMonth: String = todayDateString().take(7),
    val compareMonth1: String = todayDateString().take(7),
    val compareMonth2: String = previousMonthString(todayDateString().take(7)),
    val chartRangeDays: Int = 7,
    val entries: Map<String, DailyEntry> = emptyMap(),
    val settings: UserSettings = UserSettings(),
    val isLocked: Boolean = false,
    val isInitialized: Boolean = false,
    val gratitudeSearch: String = "",
    val diarySearch: String = "",
) {
    val activeEntry: DailyEntry
        get() = entries[activeDate] ?: DailyEntry(date = activeDate)

    val activeScore: DayScore
        get() = activeEntry.calculateScore()

    val streak: Int
        get() = computeStreak(entries)

    val activeMonthAvg: Int
        get() {
            val prefix = activeDate.take(7)
            val scores = entries.filterKeys { it.startsWith(prefix) }
                .values.map { it.calculateScore().total }
                .filter { it > 0 }
            return if (scores.isEmpty()) 0 else kotlin.math.round(scores.average()).toInt()
        }

    fun chartPoints(): List<ChartPoint> {
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val cal = Calendar.getInstance()
        val points = mutableListOf<ChartPoint>()
        for (i in chartRangeDays - 1 downTo 0) {
            cal.time = Date()
            cal.add(Calendar.DAY_OF_YEAR, -i)
            val ds = fmt.format(cal.time)
            val sc = entries[ds]?.calculateScore()?.total ?: 0
            points += ChartPoint(label = ds.substring(5), date = ds, score = sc)
        }
        return points
    }

    fun categoryAverages(): List<Float> {
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val cal = Calendar.getInstance()
        val sums = FloatArray(6)
        var count = 0
        for (i in chartRangeDays - 1 downTo 0) {
            cal.time = Date()
            cal.add(Calendar.DAY_OF_YEAR, -i)
            val ds = fmt.format(cal.time)
            val entry = entries[ds]
            if (entry != null) {
                val s = entry.calculateScore()
                if (s.total > 0) {
                    sums[0] += s.loa
                    sums[1] += s.fear
                    sums[2] += s.mind
                    sums[3] += s.learn
                    sums[4] += s.grat
                    sums[5] += s.diary
                    count++
                }
            }
        }
        val den = if (count == 0) 1f else count.toFloat()
        return sums.map { it / den }
    }

    fun monthSummary(monthKey: String): MonthSummary {
        val monthEntries = entries.filterKeys { it.startsWith(monthKey) }
            .values.map { it.calculateScore() }
            .filter { it.total > 0 }
        if (monthEntries.isEmpty()) {
            return MonthSummary(monthKey, 0, 0, List(6) { 0f })
        }
        val avg = kotlin.math.round(monthEntries.map { it.total }.average()).toInt()
        val den = monthEntries.size.toFloat()
        val cats = listOf(
            monthEntries.sumOf { it.loa } / den,
            monthEntries.sumOf { it.fear } / den,
            monthEntries.sumOf { it.mind } / den,
            monthEntries.sumOf { it.learn } / den,
            monthEntries.sumOf { it.grat } / den,
            monthEntries.sumOf { it.diary } / den,
        )
        return MonthSummary(monthKey, avg, monthEntries.size, cats)
    }
}

sealed interface ToastEvent {
    data object Saved : ToastEvent
    data object Deleted : ToastEvent
    data object Cleared : ToastEvent
    data object Restored : ToastEvent
    data object InvalidJson : ToastEvent
    data object Exported : ToastEvent
    data object PinFourDigits : ToastEvent
    data object PinSet : ToastEvent
    data object PinCleared : ToastEvent
    data object NotificationDenied : ToastEvent
}

class JournalViewModel(application: Application) : AndroidViewModel(application) {
    private val db = AppDatabase.getInstance(application)
    private val journalRepo = JournalRepository(db.dailyEntryDao())
    private val settingsRepo = SettingsRepository(application)

    private val _navState = MutableStateFlow(NavState())
    private val _isLocked = MutableStateFlow(false)
    private val _isInitialized = MutableStateFlow(false)
    private val _toastEvents = MutableSharedFlow<ToastEvent>(extraBufferCapacity = 8)
    val toastEvents: SharedFlow<ToastEvent> = _toastEvents.asSharedFlow()

    init {
        viewModelScope.launch {
            val initialSettings = settingsRepo.settings.first()
            _isLocked.value = initialSettings.hasPin
            _isInitialized.value = true
        }
    }

    val uiState: StateFlow<MainUiState> = combine(
        _navState,
        journalRepo.allEntries,
        settingsRepo.settings,
        _isLocked,
        _isInitialized,
    ) { nav, entries, settings, locked, init ->
        MainUiState(
            activeTab = nav.activeTab,
            activeTrackTab = nav.activeTrackTab,
            activeDate = nav.activeDate,
            calendarMonth = nav.calendarMonth,
            compareMonth1 = nav.compareMonth1,
            compareMonth2 = nav.compareMonth2,
            chartRangeDays = nav.chartRangeDays,
            entries = entries,
            settings = settings,
            isLocked = locked,
            isInitialized = init,
            gratitudeSearch = nav.gratitudeSearch,
            diarySearch = nav.diarySearch,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = MainUiState()
    )

    private data class NavState(
        val activeTab: MainTab = MainTab.HOME,
        val activeTrackTab: TrackSubTab = TrackSubTab.LOA,
        val activeDate: String = todayDateString(),
        val calendarMonth: String = todayDateString().take(7),
        val compareMonth1: String = todayDateString().take(7),
        val compareMonth2: String = previousMonthString(todayDateString().take(7)),
        val chartRangeDays: Int = 7,
        val gratitudeSearch: String = "",
        val diarySearch: String = "",
    )

    fun switchTab(tab: MainTab) {
        _navState.value = _navState.value.copy(activeTab = tab)
    }

    fun openTrack(subTab: TrackSubTab) {
        _navState.value = _navState.value.copy(activeTab = MainTab.TRACK, activeTrackTab = subTab)
    }

    fun setActiveDate(date: String) {
        if (date.length == 10) {
            _navState.value = _navState.value.copy(
                activeDate = date,
                calendarMonth = date.take(7)
            )
        }
    }

    fun stepActiveDate(deltaDays: Int) {
        val next = addDaysToDate(_navState.value.activeDate, deltaDays)
        setActiveDate(next)
    }

    fun goToday() {
        setActiveDate(todayDateString())
    }

    fun stepCalendarMonth(deltaMonths: Int) {
        _navState.value = _navState.value.copy(
            calendarMonth = addMonthsToKey(_navState.value.calendarMonth, deltaMonths)
        )
    }

    fun stepCompareMonth(which: Int, deltaMonths: Int) {
        val cur = _navState.value
        if (which == 1) {
            _navState.value = cur.copy(compareMonth1 = addMonthsToKey(cur.compareMonth1, deltaMonths))
        } else {
            _navState.value = cur.copy(compareMonth2 = addMonthsToKey(cur.compareMonth2, deltaMonths))
        }
    }

    fun setChartRange(days: Int) {
        _navState.value = _navState.value.copy(chartRangeDays = days)
    }

    fun setGratitudeSearch(q: String) {
        _navState.value = _navState.value.copy(gratitudeSearch = q)
    }

    fun setDiarySearch(q: String) {
        _navState.value = _navState.value.copy(diarySearch = q)
    }

    fun updateActiveEntry(showToast: Boolean = false, transform: (DailyEntry) -> DailyEntry) {
        val date = _navState.value.activeDate
        val current = uiState.value.entries[date] ?: DailyEntry(date = date)
        val timestamp = SimpleDateFormat("dd MMM, hh:mm a", Locale.getDefault()).format(Date())
        val updated = transform(current).copy(diaryUpdatedAt = timestamp)
        viewModelScope.launch {
            journalRepo.saveEntry(updated)
            if (showToast) {
                _toastEvents.tryEmit(ToastEvent.Saved)
            }
        }
    }

    fun saveExplicitToast() {
        val date = _navState.value.activeDate
        val current = uiState.value.entries[date] ?: DailyEntry(date = date)
        val timestamp = SimpleDateFormat("dd MMM, hh:mm a", Locale.getDefault()).format(Date())
        viewModelScope.launch {
            journalRepo.saveEntry(current.copy(diaryUpdatedAt = timestamp))
            _toastEvents.tryEmit(ToastEvent.Saved)
        }
    }

    fun deleteActiveDay() {
        val date = _navState.value.activeDate
        viewModelScope.launch {
            journalRepo.deleteDate(date)
            _toastEvents.tryEmit(ToastEvent.Deleted)
        }
    }

    fun wipeAllData() {
        viewModelScope.launch {
            journalRepo.wipeAll()
            _toastEvents.tryEmit(ToastEvent.Cleared)
        }
    }

    fun toggleLanguage() {
        val next = if (uiState.value.settings.isHindi) "en" else "hi"
        setLanguage(next)
    }

    fun setLanguage(lang: String) {
        viewModelScope.launch {
            settingsRepo.setLanguage(lang)
        }
    }

    fun setThemeMode(mode: ThemeMode) {
        viewModelScope.launch {
            settingsRepo.setThemeMode(mode)
        }
    }

    fun setPin(pin: String): Boolean {
        if (!pin.matches(Regex("^\\d{4}$"))) {
            _toastEvents.tryEmit(ToastEvent.PinFourDigits)
            return false
        }
        viewModelScope.launch {
            settingsRepo.setPin(pin)
            _toastEvents.tryEmit(ToastEvent.PinSet)
        }
        return true
    }

    fun clearPin() {
        viewModelScope.launch {
            settingsRepo.clearPin()
            _isLocked.value = false
            _toastEvents.tryEmit(ToastEvent.PinCleared)
        }
    }

    fun lockNow() {
        if (uiState.value.settings.hasPin) {
            _isLocked.value = true
        }
    }

    fun attemptUnlock(inputPin: String): Boolean {
        val ok = settingsRepo.verifyPin(inputPin, uiState.value.settings)
        if (ok) _isLocked.value = false
        return ok
    }

    fun updateReminder(slot: ReminderSlot, time: String, enabled: Boolean) {
        viewModelScope.launch {
            settingsRepo.updateReminder(slot, time, enabled)
            ReminderScheduler.schedule(getApplication(), slot, time, enabled)
        }
    }

    fun emitNotificationDenied() {
        _toastEvents.tryEmit(ToastEvent.NotificationDenied)
    }

    fun buildJsonBackup(): String = BackupSerializer.exportJson(uiState.value.entries, uiState.value.settings)

    fun buildCsvBackup(): String = BackupSerializer.exportCsv(uiState.value.entries)

    fun notifyExported() {
        _toastEvents.tryEmit(ToastEvent.Exported)
    }

    fun restoreFromJson(rawJson: String) {
        viewModelScope.launch {
            try {
                val (parsedEntries, lang) = withContext(Dispatchers.Default) {
                    BackupSerializer.parseBackupJson(rawJson)
                }
                journalRepo.saveAll(parsedEntries)
                if (lang != null) settingsRepo.setLanguage(lang)
                _toastEvents.tryEmit(ToastEvent.Restored)
            } catch (_: Exception) {
                _toastEvents.tryEmit(ToastEvent.InvalidJson)
            }
        }
    }
}

fun todayDateString(): String =
    SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

fun addDaysToDate(dateStr: String, delta: Int): String {
    val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
    val cal = Calendar.getInstance()
    cal.time = try { fmt.parse(dateStr) ?: Date() } catch (_: Exception) { Date() }
    cal.add(Calendar.DAY_OF_YEAR, delta)
    return fmt.format(cal.time)
}

fun addMonthsToKey(monthKey: String, delta: Int): String {
    val fmt = SimpleDateFormat("yyyy-MM", Locale.US)
    val cal = Calendar.getInstance()
    cal.time = try { fmt.parse(monthKey) ?: Date() } catch (_: Exception) { Date() }
    cal.add(Calendar.MONTH, delta)
    return fmt.format(cal.time)
}

fun previousMonthString(monthKey: String): String = addMonthsToKey(monthKey, -1)

fun formatReadableDate(dateStr: String, isHindi: Boolean): String {
    val inFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
    val locale = if (isHindi) Locale("hi", "IN") else Locale.getDefault()
    val outFmt = SimpleDateFormat("EEE, dd MMM yyyy", locale)
    return try {
        val d = inFmt.parse(dateStr) ?: return dateStr
        outFmt.format(d)
    } catch (_: Exception) {
        dateStr
    }
}

fun formatMonthLabel(monthKey: String, isHindi: Boolean): String {
    val inFmt = SimpleDateFormat("yyyy-MM", Locale.US)
    val locale = if (isHindi) Locale("hi", "IN") else Locale.getDefault()
    val outFmt = SimpleDateFormat("MMM yyyy", locale)
    return try {
        val d = inFmt.parse(monthKey) ?: return monthKey
        outFmt.format(d)
    } catch (_: Exception) {
        monthKey
    }
}

fun computeStreak(entries: Map<String, DailyEntry>): Int {
    val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
    val cal = Calendar.getInstance()
    var streak = 0
    while (true) {
        val ds = fmt.format(cal.time)
        val entry = entries[ds]
        if (entry != null && entry.calculateScore().total > 0) {
            streak++
            cal.add(Calendar.DAY_OF_YEAR, -1)
        } else {
            break
        }
    }
    return streak
}

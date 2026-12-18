package com.notifyhub.client.ui

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.ui.platform.LocalConfiguration
import com.notifyhub.client.data.ApiClient
import com.notifyhub.client.data.AppLogger
import com.notifyhub.client.R
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Flag
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.SearchOff
import androidx.compose.material.icons.filled.Inbox
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.ViewList
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.DoneAll
import androidx.compose.material.icons.filled.Drafts
import androidx.compose.material.icons.filled.Email
import androidx.compose.material.icons.filled.VolumeOff
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Badge
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.notifyhub.client.data.ConfigStore
import com.notifyhub.client.data.I18n
import com.notifyhub.client.data.LocalMessage
import com.notifyhub.client.data.MessageFilter
import com.notifyhub.client.data.MessageStore
import com.notifyhub.client.data.ClientConfig
import com.notifyhub.client.service.PollService
import java.text.SimpleDateFormat
import java.util.Locale
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.ViewList
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.CreditCard

// TopicGroup, groupByTopic, TOPIC_PREVIEW_MAX_CHARS, TOPIC_CARD_VERTICAL_PADDING
// are defined in Models.kt in the same package

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun MainScreen(
    config: ClientConfig,
    pollService: PollService?,
    onOpenSettings: () -> Unit,
    onCompose: () -> Unit = {},
    openMessageId: String? = null,
    onMessageOpened: () -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val i18n = { key: String -> I18n[key] }

    // Reactive state from Room (auto-updates on DB changes)
    // Use remember to keep Flow identity stable across recompositions (prevents cursor race)
    val allMessagesFlow = remember { MessageStore.getAllFlow(context) }
    val allMessages by allMessagesFlow.collectAsState(initial = emptyList())
    val unreadCountFlow = remember { MessageStore.getUnreadCountFlow(context) }
    val unreadCount by unreadCountFlow.collectAsState(initial = 0)
    // Use rememberSaveable so these survive Activity recreation (no skeleton re-trigger on resume)
    var roomDataLoaded by rememberSaveable { mutableStateOf(false) }
    var startupDelayDone by rememberSaveable { mutableStateOf(false) }

    // Mark Room data as loaded once the flow emits (even if empty)
    LaunchedEffect(Unit) {
        snapshotFlow { allMessages.isNotEmpty() }
            .first { true } // Wait for first emission (empty or not)
        roomDataLoaded = true
    }
    // Ensure skeleton shows for at least a short duration on cold start
    LaunchedEffect(Unit) {
        kotlinx.coroutines.delay(400)
        startupDelayDone = true
    }
    val isLoading = !roomDataLoaded || !startupDelayDone

    var showSearch by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }
    var debouncedSearchQuery by remember { mutableStateOf("") }
    val bodyCache = remember { mutableStateMapOf<String, String>() }

    // Filter state
    var currentFilter by remember { mutableStateOf(MessageFilter.ALL) }
    var showFilterMenu by remember { mutableStateOf(false) }
    var showFilterDropdown by remember { mutableStateOf(false) }

    // Selection mode state
    var selectionMode by remember { mutableStateOf(false) }
    val selectedIds = remember { mutableStateListOf<String>() }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    var showDeleteTopicConfirm by remember { mutableStateOf(false) }
    var deleteTopicAlsoServer by remember { mutableStateOf(false) }
    var showClearAllConfirm by remember { mutableStateOf(false) }

    // Range selection state (long-press + drag)
    var rangeSelectStartId by remember { mutableStateOf<String?>(null) }
    var rangeSelectStartY by remember { mutableStateOf(0f) }
    var rangeSelectPrevId by remember { mutableStateOf<String?>(null) }
    val listState = remember { androidx.compose.foundation.lazy.LazyListState(0, 0) }
    var listTopPx by remember { mutableStateOf(0f) }

    // Scroll-to-top FAB visibility: show when scrolled past 5 items
    val showScrollToTop by remember {
        derivedStateOf { listState.firstVisibleItemIndex > 5 }
    }

    // Detail screen state
    var selectedMessage by remember { mutableStateOf<LocalMessage?>(null) }

    // Handle notification click — open message detail or show deleted toast
    LaunchedEffect(openMessageId) {
        if (openMessageId != null) {
            val msg = withContext(Dispatchers.IO) { MessageStore.getById(context, openMessageId) }
            if (msg != null) {
                // Mark it read, as the list-tap path does. Opening from a notification used to only
                // set selectedMessage, so the message stayed bold and the unread count never
                // dropped — MessageDetailScreen makes no MessageStore call to compensate.
                if (!msg.read) {
                    withContext(Dispatchers.IO) {
                        try { MessageStore.markAsRead(context, msg.id) }
                        catch (e: Exception) { AppLogger.e("MainScreen", "Mark read failed", e) }
                    }
                    selectedMessage = msg.copy(read = true)
                } else {
                    selectedMessage = msg
                }
            } else {
                Toast.makeText(context, I18n["msg_deleted"], Toast.LENGTH_SHORT).show()
            }
            onMessageOpened()
        }
    }

    // Topic view state
    var viewMode by remember { mutableStateOf(ConfigStore.getViewMode(context)) }
    var topicDetailKey by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(searchQuery) {
        if (searchQuery.isNotBlank()) kotlinx.coroutines.delay(200)
        debouncedSearchQuery = searchQuery
    }
    var filtered by remember { mutableStateOf<List<LocalMessage>>(emptyList()) }
    LaunchedEffect(currentFilter, debouncedSearchQuery) {
        MessageStore.getFilteredFlow(context, currentFilter, debouncedSearchQuery).collect { filtered = it }
    }

    // A selection only means something against the list it was made on. When the visible set
    // changes underneath it (filter, query, view mode, or opening and closing a topic), drop it:
    // otherwise "Delete (N selected)" reaches messages the user cannot see. Declared here rather
    // than reusing exitSelectionMode(), which is a local function defined further down the body.
    LaunchedEffect(currentFilter, searchQuery, viewMode, topicDetailKey) {
        if (selectionMode) {
            selectionMode = false
            selectedIds.clear()
        }
    }

    // Snackbar state for undo
    val snackbarHostState = remember { SnackbarHostState() }
    var lastDeletedMessage by remember { mutableStateOf<LocalMessage?>(null) }
    var lastDeletedTopicMessages by remember { mutableStateOf<List<LocalMessage>?>(null) }
    var lastDeletedTopicName by remember { mutableStateOf("") }

    val isConnected = pollService?.isConnected?.value == true
    val isSyncing = pollService?.isSyncing?.value == true
    val connectionMode = pollService?.actualConnectionMode?.value ?: "poll"
    val isOfflineMode = pollService?.isOfflineMode?.value == true
    val lastError = pollService?.lastError?.value
    val hasError = !isConnected && !isOfflineMode && lastError != null
    var isMuted by remember { mutableStateOf(ConfigStore.isMuted(context)) }

    // Backfill topic metadata/icons on existing local rows (older FCM payloads could drop
    // topicIcon). The server topic is authoritative; runs on connect and credential changes.
    LaunchedEffect(config.serverUrl, config.jwtToken, isConnected) {
        if (!isConnected || config.serverUrl.isBlank() || config.jwtToken.isBlank()) return@LaunchedEffect
        val topics = withContext(Dispatchers.IO) {
            ApiClient(config.serverUrl, config.jwtToken).getTopics()
        }
        if (topics.isNotEmpty()) {
            withContext(Dispatchers.IO) {
                try { MessageStore.applyTopicMetadata(context, topics) }
                catch (e: Exception) { AppLogger.e("MainScreen", "Apply topic metadata failed", e) }
            }
        }
    }

    // Connection timeout: show offline dialog after 5 seconds of connecting
    var connectionStartTime by remember { mutableStateOf(System.currentTimeMillis()) }
    var hasTimedOut by remember { mutableStateOf(false) }

    // Reset timeout when connection state changes
    LaunchedEffect(isConnected) {
        if (isConnected) {
            hasTimedOut = false
        }
    }

    // Start timeout timer when not connected
    LaunchedEffect(isConnected, isOfflineMode) {
        // Clear first: entering offline mode must withdraw the dialog, and the old code only
        // reset the flag while `!isOfflineMode`, so choosing "Offline mode" left the dialog up
        // forever and the cached message list unreachable.
        if (isConnected || isOfflineMode) {
            hasTimedOut = false
            return@LaunchedEffect
        }
        connectionStartTime = System.currentTimeMillis()
        hasTimedOut = false
        kotlinx.coroutines.delay(5000)
        if (!isConnected && !isOfflineMode) {
            hasTimedOut = true
        }
    }

    // Refresh mute state periodically
    LaunchedEffect(Unit) {
        while (true) {
            kotlinx.coroutines.delay(30_000)
            isMuted = ConfigStore.isMuted(context)
        }
    }

    // Auto-clean: run on startup, then every 12 hours.
    //
    // This effect only exists while MainScreen is composed, and Settings is a sibling screen in
    // AnimatedContent — so it was cancelled while settings were open, and setting "1 day" with
    // three months of history deleted nothing now and possibly nothing for twelve hours. Settings
    // now runs the cleanup directly when the value changes; this loop stays as the periodic sweep.
    LaunchedEffect(Unit) {
        val twelveHours = 12 * 3600_000L
        while (true) {
            val days = ConfigStore.getAutoCleanDays(context)
            if (days > 0) {
                try { MessageStore.cleanOldMessages(context, days) }
                catch (e: Exception) { AppLogger.e("MainScreen", "Auto-clean failed", e) }
            }
            kotlinx.coroutines.delay(twelveHours)
        }
    }

    val visibleMessages by remember {
        derivedStateOf {
            val detailKey = topicDetailKey
            if (detailKey != null) {
                filtered.filter { (it.topicId ?: "__no_topic__") == detailKey }
            } else {
                filtered
            }
        }
    }

    fun exitSelectionMode() {
        selectionMode = false
        selectedIds.clear()
        rangeSelectStartId = null
        rangeSelectPrevId = null
    }

    fun selectRange(list: List<LocalMessage>, fromId: String, toId: String) {
        val fromIdx = list.indexOfFirst { it.id == fromId }
        val toIdx = list.indexOfFirst { it.id == toId }
        if (fromIdx < 0 || toIdx < 0) return
        val (start, end) = if (fromIdx <= toIdx) fromIdx to toIdx else toIdx to fromIdx
        val rangeIds = (start..end).map { list[it].id }.toSet()
        selectedIds.clear()
        selectedIds.addAll(rangeIds)
    }

    fun openMessageDetail(msg: LocalMessage) {
        scope.launch {
            try {
                val full = withContext(Dispatchers.IO) { MessageStore.getById(context, msg.id) } ?: msg
                selectedMessage = if (msg.read) full else full.copy(read = true)
            } catch (e: Exception) {
                AppLogger.e("MainScreen", "Load message detail failed", e)
                selectedMessage = msg
            }
        }
    }

    fun copyMessageBody(msg: LocalMessage) {
        scope.launch {
            val body = if (msg.bodyLoaded) msg.body else {
                try { withContext(Dispatchers.IO) { MessageStore.getBody(context, msg.id) } ?: msg.body }
                catch (e: Exception) { AppLogger.e("MainScreen", "Load message body failed", e); msg.body }
            }
            val clipboard = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            clipboard.setPrimaryClip(android.content.ClipData.newPlainText("message", body))
            Toast.makeText(context, I18n["copied"], Toast.LENGTH_SHORT).show()
        }
    }

    // Show snackbar when message is deleted
    LaunchedEffect(lastDeletedMessage) {
        lastDeletedMessage?.let { deleted ->
            val result = snackbarHostState.showSnackbar(
                message = I18n["msg_deleted"],
                actionLabel = I18n["undo"],
                duration = SnackbarDuration.Short
            )
            if (result == SnackbarResult.ActionPerformed) {
                scope.launch {
                    try { MessageStore.insert(context, deleted) }
                    catch (e: Exception) { AppLogger.e("MainScreen", "Undo insert failed", e) }
                }
            }
            lastDeletedMessage = null
        }
    }

    // Show snackbar when topic messages are deleted
    LaunchedEffect(lastDeletedTopicMessages) {
        lastDeletedTopicMessages?.let { deleted ->
            val result = snackbarHostState.showSnackbar(
                message = "${I18n["topic_deleted"]} ($lastDeletedTopicName)",
                actionLabel = I18n["undo"],
                duration = SnackbarDuration.Short
            )
            if (result == SnackbarResult.ActionPerformed) {
                scope.launch {
                    try {
                        for (msg in deleted) { MessageStore.insert(context, msg) }
                    } catch (e: Exception) { AppLogger.e("MainScreen", "Undo topic insert failed", e) }
                }
            }
            lastDeletedTopicMessages = null
        }
    }

    val slideSpec = tween<androidx.compose.animation.ContentTransform>(300)

    // The whole screen (list and detail alike) sits in one Box so the undo snackbar outlives a
    // detail open. Its host used to live inside the Scaffold below, which the AnimatedContent
    // disposes when a message opens, making a pending undo invisible and unrecoverable.
    androidx.compose.foundation.layout.Box(modifier = Modifier.fillMaxSize()) {

    AnimatedContent(
        targetState = selectedMessage?.id,
        transitionSpec = {
            if (targetState != null) {
                slideInHorizontally(tween(300)) { it } togetherWith slideOutHorizontally(tween(300)) { -it / 3 }
            } else {
                slideInHorizontally(tween(300)) { -it / 3 } togetherWith slideOutHorizontally(tween(300)) { it }
            }
        },
        label = "messageDetailTransition"
    ) { detailMsgId ->
    if (detailMsgId != null) {
        val msg = remember(detailMsgId) { selectedMessage } ?: return@AnimatedContent
        MessageDetailScreen(
            msg = msg,
            onBack = { selectedMessage = null },
            onDownload = { url, filename ->
                try {
                    openMessageUrl(context, url)
                } catch (_: Exception) {
                    Toast.makeText(context, "Cannot open URL", Toast.LENGTH_SHORT).show()
                }
            }
        )
    } else {

    Scaffold(
        // The host is hoisted to the top level of this screen (see the Box above), so it is not
        // disposed when the detail view replaces the list.
        snackbarHost = {},
        floatingActionButton = {
            Column(
                horizontalAlignment = Alignment.End,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                // Scroll-to-top FAB (appears when scrolled down)
                AnimatedVisibility(
                    visible = showScrollToTop && !selectionMode,
                    enter = fadeIn(animationSpec = tween(300)),
                    exit = fadeOut(animationSpec = tween(200))
                ) {
                    SmallFloatingActionButton(
                        onClick = {
                            scope.launch { listState.animateScrollToItem(0) }
                        },
                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                        shape = CircleShape,
                    ) {
                        Icon(
                            Icons.Default.KeyboardArrowUp,
                            contentDescription = "Scroll to top",
                        )
                    }
                }
                // Compose FAB
                if (!selectionMode) {
                    FloatingActionButton(
                        onClick = onCompose,
                        containerColor = MaterialTheme.colorScheme.primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary,
                        shape = CircleShape,
                    ) {
                        Icon(Icons.Default.Add, contentDescription = i18n("compose_title"))
                    }
                }
            }
        },
        topBar = {
            TopAppBar(
                title = {
                    if (selectionMode) {
                        Text("${selectedIds.size} ${i18n("selected")}", fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                    } else {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                if (isSyncing) i18n("dash_updating") else i18n("tab_messages"),
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 16.sp
                            )
                            if (unreadCount > 0) {
                                Spacer(Modifier.width(6.dp))
                                Badge { Text(unreadCount.toString()) }
                            }
                            Spacer(Modifier.width(12.dp))
                            if (isOfflineMode) {
                                Box(modifier = Modifier.size(8.dp).clip(CircleShape).background(MaterialTheme.colorScheme.error))
                                Spacer(Modifier.width(4.dp))
                                Text(i18n("status_offline"), fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
                            } else if (isConnected) {
                                Box(modifier = Modifier.size(8.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary))
                                Spacer(Modifier.width(4.dp))
                                Text(connectionMode.uppercase(), fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
                            } else if (hasError) {
                                Box(modifier = Modifier.size(8.dp).clip(CircleShape).background(MaterialTheme.colorScheme.error))
                                Spacer(Modifier.width(4.dp))
                                Text(i18n("status_error"), fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
                            } else {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(14.dp),
                                    strokeWidth = 2.dp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Spacer(Modifier.width(4.dp))
                                Text(i18n("status_connecting"), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            if (isMuted) {
                                Spacer(Modifier.width(8.dp))
                                Icon(
                                    Icons.Default.VolumeOff,
                                    contentDescription = i18n("muted"),
                                    modifier = Modifier.size(16.dp),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                },
                actions = {
                    if (selectionMode) {
                        // Derive the same test the icon uses, so the icon and the click can never
                        // disagree. Without the isNotEmpty guard, an emptied filter made the click
                        // "select all" on a list of zero and clear a live selection instead.
                        val allSelected = selectedIds.size == visibleMessages.size && visibleMessages.isNotEmpty()
                        IconButton(onClick = {
                            if (allSelected) {
                                selectedIds.clear()
                            } else {
                                selectedIds.clear()
                                selectedIds.addAll(visibleMessages.map { it.id })
                            }
                        }) {
                            Icon(
                                Icons.Default.SelectAll,
                                contentDescription = i18n("select_all"),
                                tint = if (allSelected) MaterialTheme.colorScheme.primary
                                       else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        IconButton(onClick = { showDeleteConfirm = true }) {
                            Icon(Icons.Default.Delete, contentDescription = i18n("delete"), tint = MaterialTheme.colorScheme.error)
                        }
                        IconButton(onClick = { exitSelectionMode() }) {
                            Icon(Icons.Default.Close, contentDescription = i18n("cancel"))
                        }
                    } else {
                        val isWideScreen = LocalConfiguration.current.screenWidthDp >= 600

                        IconButton(onClick = {
                            // Hiding the box has to drop the query too: it kept filtering the
                            // list with nothing on screen to say why it looked short.
                            if (showSearch) searchQuery = ""
                            showSearch = !showSearch
                        }) {
                            Icon(Icons.Default.Search, contentDescription = i18n("search"))
                        }

                        if (isWideScreen) {
                            // View toggle
                            IconButton(onClick = {
                                val newMode = when (viewMode) {
                                    "messages" -> "topics"
                                    "topics" -> "cards"
                                    "cards" -> "messages"
                                    else -> "messages"
                                }
                                viewMode = newMode
                                topicDetailKey = null
                                ConfigStore.setViewMode(context, newMode)
                            }) {
                                Icon(
                                    when (viewMode) {
                                        "messages" -> Icons.Default.GridView
                                        "topics" -> Icons.Default.CreditCard
                                        "cards" -> Icons.Default.ViewList
                                        else -> Icons.Default.GridView
                                    },
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary
                                )
                            }
                            // Filter dropdown
                            Box {
                                IconButton(onClick = { showFilterDropdown = true }) {
                                    Icon(Icons.Default.FilterList, contentDescription = i18n("filter"), tint = if (currentFilter != MessageFilter.ALL) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                DropdownMenu(expanded = showFilterDropdown, onDismissRequest = { showFilterDropdown = false }) {
                                    DropdownMenuItem(text = { Text(i18n("filter_all")) }, onClick = { currentFilter = MessageFilter.ALL; showFilterDropdown = false }, leadingIcon = { if (currentFilter == MessageFilter.ALL) Icon(Icons.Default.Check, null, tint = MaterialTheme.colorScheme.primary) })
                                    DropdownMenuItem(text = { Text(i18n("filter_unread")) }, onClick = { currentFilter = MessageFilter.UNREAD; showFilterDropdown = false }, leadingIcon = { if (currentFilter == MessageFilter.UNREAD) Icon(Icons.Default.Check, null, tint = MaterialTheme.colorScheme.primary) })
                                    DropdownMenuItem(text = { Text(i18n("filter_read")) }, onClick = { currentFilter = MessageFilter.READ; showFilterDropdown = false }, leadingIcon = { if (currentFilter == MessageFilter.READ) Icon(Icons.Default.Check, null, tint = MaterialTheme.colorScheme.primary) })
                                    DropdownMenuItem(text = { Text(i18n("filter_flagged")) }, onClick = { currentFilter = MessageFilter.FLAGGED; showFilterDropdown = false }, leadingIcon = { if (currentFilter == MessageFilter.FLAGGED) Icon(Icons.Default.Check, null, tint = MaterialTheme.colorScheme.primary) })
                                }
                            }
                            // Settings
                            IconButton(onClick = { onOpenSettings() }) {
                                Icon(Icons.Default.Settings, contentDescription = i18n("settings"))
                            }
                        }

                        // Menu button (always visible, but fewer items on wide screen)
                        Box {
                            IconButton(onClick = { showFilterMenu = true }) {
                                Icon(Icons.Default.MoreVert, contentDescription = i18n("settings"))
                            }
                            DropdownMenu(
                                expanded = showFilterMenu,
                                onDismissRequest = { showFilterMenu = false }
                            ) {
                                if (!isWideScreen) {
                                    // View toggle
                                    DropdownMenuItem(
                                        text = {
                                            Text(when (viewMode) {
                                                "messages" -> I18n["topic_view"]
                                                "topics" -> I18n["card_view"]
                                                "cards" -> I18n["message_view"]
                                                else -> I18n["topic_view"]
                                            })
                                        },
                                        onClick = {
                                            val newMode = when (viewMode) {
                                                "messages" -> "topics"
                                                "topics" -> "cards"
                                                "cards" -> "messages"
                                                else -> "messages"
                                            }
                                            viewMode = newMode
                                            topicDetailKey = null
                                            ConfigStore.setViewMode(context, newMode)
                                            showFilterMenu = false
                                        },
                                        leadingIcon = {
                                            Icon(
                                                when (viewMode) {
                                                    "messages" -> Icons.Default.GridView
                                                    "topics" -> Icons.Default.CreditCard
                                                    "cards" -> Icons.Default.ViewList
                                                    else -> Icons.Default.GridView
                                                },
                                                contentDescription = null,
                                                tint = MaterialTheme.colorScheme.primary
                                            )
                                        }
                                    )
                                    HorizontalDivider()
                                    // Filter options
                                    DropdownMenuItem(
                                        text = { Text(i18n("filter_all")) },
                                        onClick = { currentFilter = MessageFilter.ALL; showFilterMenu = false },
                                        leadingIcon = { if (currentFilter == MessageFilter.ALL) Icon(Icons.Default.Check, null, tint = MaterialTheme.colorScheme.primary) }
                                    )
                                    DropdownMenuItem(
                                        text = { Text(i18n("filter_unread")) },
                                        onClick = { currentFilter = MessageFilter.UNREAD; showFilterMenu = false },
                                        leadingIcon = { if (currentFilter == MessageFilter.UNREAD) Icon(Icons.Default.Check, null, tint = MaterialTheme.colorScheme.primary) }
                                    )
                                    DropdownMenuItem(
                                        text = { Text(i18n("filter_read")) },
                                        onClick = { currentFilter = MessageFilter.READ; showFilterMenu = false },
                                        leadingIcon = { if (currentFilter == MessageFilter.READ) Icon(Icons.Default.Check, null, tint = MaterialTheme.colorScheme.primary) }
                                    )
                                    DropdownMenuItem(
                                        text = { Text(i18n("filter_flagged")) },
                                        onClick = { currentFilter = MessageFilter.FLAGGED; showFilterMenu = false },
                                        leadingIcon = { if (currentFilter == MessageFilter.FLAGGED) Icon(Icons.Default.Check, null, tint = MaterialTheme.colorScheme.primary) }
                                    )
                                    HorizontalDivider()
                                }
                                // Mark all as read
                                DropdownMenuItem(
                                    text = { Text(i18n("mark_all_read")) },
                                    onClick = {
                                        showFilterMenu = false
                                        scope.launch {
                                            try { MessageStore.markAllAsRead(context, topicDetailKey) }
                                            catch (e: Exception) { AppLogger.e("MainScreen", "Mark all read failed", e) }
                                        }
                                    },
                                    leadingIcon = { Icon(Icons.Default.DoneAll, contentDescription = null) }
                                )
                                // Clear messages
                                DropdownMenuItem(
                                    text = { Text(if (topicDetailKey != null) I18n["clear_topic_messages"] else i18n("clear_all_messages")) },
                                    onClick = {
                                        showFilterMenu = false
                                        showClearAllConfirm = true
                                    },
                                    leadingIcon = { Icon(Icons.Default.DeleteSweep, contentDescription = null, tint = MaterialTheme.colorScheme.error) }
                                )
                                if (!isWideScreen) {
                                    // Settings
                                    DropdownMenuItem(
                                        text = { Text(i18n("settings")) },
                                        onClick = { showFilterMenu = false; onOpenSettings() },
                                        leadingIcon = { Icon(Icons.Default.Settings, contentDescription = null) }
                                    )
                                }
                            }
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface
                )
            )
        },
        contentWindowInsets = WindowInsets(0)
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            AnimatedVisibility(visible = showSearch, enter = fadeIn(), exit = fadeOut()) {
                TextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    placeholder = { Text(i18n("search_hint"), fontSize = 14.sp) },
                    singleLine = true,
                    trailingIcon = {
                        if (searchQuery.isNotEmpty()) {
                            IconButton(onClick = { searchQuery = "" }, modifier = Modifier.size(20.dp)) {
                                Icon(Icons.Default.Close, contentDescription = i18n("cancel"), modifier = Modifier.size(16.dp))
                            }
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    shape = RoundedCornerShape(24.dp),
                    colors = TextFieldDefaults.colors(
                        focusedIndicatorColor = Color.Transparent,
                        unfocusedIndicatorColor = Color.Transparent,
                        focusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                        unfocusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                    )
                )
            }

            // Swipe from left edge or press system back to return from topic detail
            if (topicDetailKey != null) {
                BackHandler { topicDetailKey = null }
            }

            // Topic detail back bar (when viewing a specific topic's messages)
            if (topicDetailKey != null) {
                val topicGroup = groupByTopic(filtered).find { it.key == topicDetailKey }
                if (topicGroup != null) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .pointerInput(Unit) {
                                val threshold = 50f * density
                                var totalDragX = 0f
                                detectHorizontalDragGestures(
                                    onDragEnd = {
                                        if (totalDragX > threshold) {
                                            topicDetailKey = null
                                        }
                                        totalDragX = 0f
                                    },
                                    onDragCancel = { totalDragX = 0f },
                                    onHorizontalDrag = { change, dragAmount ->
                                        change.consume()
                                        if (dragAmount > 0) totalDragX += dragAmount
                                    }
                                )
                            }
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        IconButton(onClick = { topicDetailKey = null }) {
                            Icon(Icons.Default.ArrowBack, contentDescription = I18n["back"])
                        }
                        TopicAvatar(
                            topicIcon = topicGroup.topicIcon,
                            topicName = topicGroup.topicName,
                            topicDisplayName = topicGroup.topicDisplayName,
                            size = 28,
                        )
                        Spacer(Modifier.width(8.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                topicGroup.topicDisplayName ?: topicGroup.topicName ?: I18n["no_topic"],
                                fontSize = 15.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (!topicGroup.topicDescription.isNullOrEmpty()) {
                                Text(
                                    topicGroup.topicDescription,
                                    fontSize = 12.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        // Entry point for the delete-topic dialog. It was reachable only through
                        // showDeleteTopicConfirm, which nothing ever set true. Only offered for a
                        // real topic: "__no_topic__" is a local grouping of untopiced messages.
                        if (topicGroup.topicId != null) {
                            IconButton(onClick = { showDeleteTopicConfirm = true }) {
                                Icon(
                                    Icons.Default.Delete,
                                    contentDescription = I18n["delete_topic"],
                                    tint = MaterialTheme.colorScheme.error
                                )
                            }
                        }
                    }
                }
            }

            if (isLoading) {
                SkeletonLoading(
                    itemCount = 6,
                    isTopicView = viewMode == "topics" && topicDetailKey == null,
                    isCardView = viewMode == "cards" && topicDetailKey == null
                )
            } else if (filtered.isEmpty()) {
                val emptyIcon = when {
                    searchQuery.isNotBlank() -> Icons.Default.SearchOff
                    currentFilter == MessageFilter.UNREAD -> Icons.Default.Check
                    currentFilter == MessageFilter.READ -> Icons.Default.DoneAll
                    currentFilter == MessageFilter.FLAGGED -> Icons.Default.Flag
                    else -> Icons.Default.Inbox
                }
                val emptyTitle = when {
                    searchQuery.isNotBlank() -> i18n("no_messages_search")
                    currentFilter == MessageFilter.UNREAD -> i18n("no_messages_unread")
                    currentFilter == MessageFilter.READ -> i18n("no_messages_read")
                    currentFilter == MessageFilter.FLAGGED -> i18n("no_messages_flagged")
                    else -> i18n("no_messages")
                }
                val emptySubtitle = if (currentFilter == MessageFilter.ALL && searchQuery.isBlank()) i18n("no_messages_hint") else null
                EmptyState(
                    icon = emptyIcon,
                    title = emptyTitle,
                    subtitle = emptySubtitle,
                )
            } else AnimatedContent(
                targetState = topicDetailKey,
                transitionSpec = {
                    if (targetState != null) {
                        slideInHorizontally(tween(300)) { it } togetherWith slideOutHorizontally(tween(300)) { -it / 3 }
                    } else {
                        slideInHorizontally(tween(300)) { -it / 3 } togetherWith slideOutHorizontally(tween(300)) { it }
                    }
                },
                label = "topicDetailTransition"
            ) { topicKey ->
            if (viewMode == "topics" && topicKey == null) {
                // ── Topic List View ──
                val topicGroups = remember(filtered) { groupByTopic(filtered) }
                LazyColumn(modifier = Modifier.fillMaxSize()) {
                    items(topicGroups, key = { it.key }) { group ->
                        val latest = group.messages.first()
                        val totalCount = group.messages.size
                        val unreadCount = group.messages.count { !it.read }
                        val displayName = group.topicDisplayName ?: group.topicName ?: I18n["no_topic"]
                        val topicDesc = group.topicDescription ?: ""
                        val preview = remember(latest.body, latest.title, latest.format) {
                            previewText(latest.body, latest.format, TOPIC_PREVIEW_MAX_CHARS)
                                .ifBlank { previewText(latest.title, null, TOPIC_PREVIEW_MAX_CHARS) }
                        }

                        // The dismiss state is remembered with no keys, so its confirmValueChange
                        // lambda is the one created on this row's first composition and is never
                        // replaced (verified against Material3 1.3.1: the field is final with no
                        // setter). Read the group through rememberUpdatedState, or the delete would
                        // use a snapshot taken before any messages that arrived since.
                        val latestGroup = rememberUpdatedState(group)
                        val latestDisplayName = rememberUpdatedState(displayName)
                        val dismissState = rememberSwipeToDismissBoxState(
                            confirmValueChange = { value ->
                                when (value) {
                                    SwipeToDismissBoxValue.EndToStart -> {
                                        val messagesToDelete = latestGroup.value.messages.toList()
                                        val topicNameForUndo = latestDisplayName.value
                                        scope.launch {
                                            lastDeletedTopicName = topicNameForUndo
                                            // Delay to let dismiss animation finish before list recomposes
                                            kotlinx.coroutines.delay(300)
                                            val ids = messagesToDelete.map { it.id }
                                            val fullMessages = withContext(Dispatchers.IO) {
                                                MessageStore.getByIds(context, ids)
                                            }.ifEmpty { messagesToDelete }
                                            MessageStore.deleteByIds(context, ids)
                                            lastDeletedTopicMessages = fullMessages
                                        }
                                        true
                                    }
                                    else -> false
                                }
                            }
                        )
                        // Reset dismiss state when topic reappears after undo
                        LaunchedEffect(group.key) {
                            if (dismissState.currentValue == SwipeToDismissBoxValue.EndToStart) {
                                dismissState.snapTo(SwipeToDismissBoxValue.Settled)
                            }
                        }

                        SwipeToDismissBox(
                            state = dismissState,
                            enableDismissFromStartToEnd = false,
                            enableDismissFromEndToStart = true,
                            backgroundContent = {
                                val color = when (dismissState.dismissDirection) {
                                    SwipeToDismissBoxValue.EndToStart -> MaterialTheme.colorScheme.error
                                    else -> Color.Transparent
                                }
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .background(color)
                                        .padding(horizontal = 20.dp),
                                    contentAlignment = Alignment.CenterEnd
                                ) {
                                    Icon(Icons.Default.Delete, contentDescription = null, tint = Color.White)
                                }
                            },
                            content = {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .background(MaterialTheme.colorScheme.surface)
                                        .clickable { topicDetailKey = group.key }
                                        .padding(horizontal = 16.dp, vertical = TOPIC_CARD_VERTICAL_PADDING),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    TopicAvatar(
                                        topicIcon = group.topicIcon,
                                        topicName = group.topicName,
                                        topicDisplayName = group.topicDisplayName,
                                        size = 40,
                                    )
                                    Spacer(Modifier.width(12.dp))
                                    Column(modifier = Modifier.weight(1f)) {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Text(displayName, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, false))
                                            Spacer(Modifier.width(6.dp))
                                            Box(modifier = Modifier.size(20.dp).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceVariant), contentAlignment = Alignment.Center) {
                                                Text(totalCount.toString(), fontSize = 10.sp, fontWeight = FontWeight.Medium)
                                            }
                                            if (unreadCount > 0) {
                                                Spacer(Modifier.width(4.dp))
                                                Box(modifier = Modifier.size(20.dp).clip(CircleShape).background(MaterialTheme.colorScheme.error), contentAlignment = Alignment.Center) {
                                                    Text(unreadCount.toString(), fontSize = 10.sp, fontWeight = FontWeight.Bold, color = Color.White)
                                                }
                                            }
                                        }
                                        if (topicDesc.isNotEmpty()) {
                                            Spacer(Modifier.height(1.dp))
                                            Text(topicDesc, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        }
                                        if (preview.isNotEmpty()) {
                                            Spacer(Modifier.height(2.dp))
                                            Text(preview, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                        }
                                    }
                                    Spacer(Modifier.width(8.dp))
                                    Text(formatRelativeTime(latest.receivedAt), fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        )
                    }
                }
            } else if (viewMode == "cards" && topicKey == null) {
                // ── Card View ──
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .fillMaxSize()
                        .onGloballyPositioned { listTopPx = it.positionInWindow().y }
                        .pointerInput(selectionMode) {
                            if (!selectionMode) return@pointerInput
                            detectDragGesturesAfterLongPress(
                                onDragStart = { offset ->
                                    rangeSelectStartY = offset.y
                                    rangeSelectPrevId = rangeSelectStartId
                                },
                                onDrag = { change, dragAmount ->
                                    change.consume()
                                    rangeSelectStartY += dragAmount.y
                                    val fingerY = rangeSelectStartY + listTopPx
                                    val visibleItems = listState.layoutInfo.visibleItemsInfo
                                    val targetItem = visibleItems.lastOrNull { item ->
                                        val itemTop = listTopPx + item.offset
                                        val itemBottom = itemTop + item.size
                                        fingerY >= itemTop && fingerY < itemBottom
                                    } ?: visibleItems.lastOrNull { item ->
                                        listTopPx + item.offset <= fingerY
                                    }
                                    if (targetItem != null && targetItem.key is String) {
                                        val targetId = targetItem.key as String
                                        if (targetId != rangeSelectPrevId) {
                                            rangeSelectPrevId = targetId
                                            rangeSelectStartId?.let { selectRange(filtered, it, targetId) }
                                        }
                                    }
                                },
                                onDragEnd = { rangeSelectPrevId = null },
                                onDragCancel = { rangeSelectPrevId = null }
                            )
                        },
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp, vertical = 8.dp)
                ) {
                    items(filtered, key = { it.id }) { msg ->
                        val cachedBody = bodyCache[msg.id] ?: if (msg.bodyLoaded) msg.body else null
                        LaunchedEffect(msg.id) {
                            if (cachedBody == null) {
                                val body = withContext(Dispatchers.IO) { MessageStore.getBody(context, msg.id) }
                                if (body != null) {
                                    if (bodyCache.size >= 200) bodyCache.remove(bodyCache.keys.first())
                                    bodyCache[msg.id] = body
                                }
                            }
                        }
                        val cardMessage = if (cachedBody != null) msg.copy(body = cachedBody, bodyLoaded = true) else msg
                        val dismissState = rememberSwipeToDismissBoxState(
                            confirmValueChange = { value ->
                                when (value) {
                                    SwipeToDismissBoxValue.EndToStart -> {
                                        scope.launch {
                                            try {
                                                val deleted = MessageStore.delete(context, msg.id)
                                                if (deleted != null) {
                                                    lastDeletedMessage = deleted
                                                }
                                            } catch (e: Exception) {
                                                AppLogger.e("MainScreen", "Delete message failed", e)
                                            }
                                        }
                                        true
                                    }
                                    SwipeToDismissBoxValue.StartToEnd -> {
                                        scope.launch {
                                            try { MessageStore.toggleFlag(context, msg.id) }
                                            catch (e: Exception) { AppLogger.e("MainScreen", "Toggle flag failed", e) }
                                        }
                                        false
                                    }
                                    else -> false
                                }
                            }
                        )
                        SwipeToDismissBox(
                            state = dismissState,
                            enableDismissFromStartToEnd = true,
                            enableDismissFromEndToStart = true,
                            backgroundContent = {
                                val direction = dismissState.dismissDirection
                                val color = when (direction) {
                                    SwipeToDismissBoxValue.StartToEnd -> MaterialTheme.colorScheme.primary
                                    SwipeToDismissBoxValue.EndToStart -> MaterialTheme.colorScheme.error
                                    else -> Color.Transparent
                                }
                                val icon = when (direction) {
                                    SwipeToDismissBoxValue.StartToEnd -> Icons.Default.Flag
                                    SwipeToDismissBoxValue.EndToStart -> Icons.Default.Delete
                                    else -> Icons.Default.Delete
                                }
                                val alignment = when (direction) {
                                    SwipeToDismissBoxValue.StartToEnd -> Alignment.CenterStart
                                    else -> Alignment.CenterEnd
                                }
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .background(color)
                                        .padding(horizontal = 20.dp),
                                    contentAlignment = alignment
                                ) {
                                    Icon(icon, contentDescription = null, tint = Color.White)
                                }
                            }
                        ) {
                            MessageCard(
                                msg = cardMessage,
                                selectionMode = selectionMode,
                                isSelected = selectedIds.contains(msg.id),
                                onLongClick = {
                                    if (!selectionMode) {
                                        selectionMode = true
                                        selectedIds.add(msg.id)
                                    }
                                    rangeSelectStartId = msg.id
                                },
                                onClick = {
                                    if (selectionMode) {
                                        if (selectedIds.contains(msg.id)) {
                                            selectedIds.remove(msg.id)
                                            if (selectedIds.isEmpty()) exitSelectionMode()
                                        } else {
                                            selectedIds.add(msg.id)
                                        }
                                    } else {
                                        if (!msg.read) {
                                            scope.launch {
                                                    try { MessageStore.markAsRead(context, msg.id) }
                                                    catch (e: Exception) { AppLogger.e("MainScreen", "Mark read failed", e) }
                                                }
                                        }
                                        openMessageDetail(msg)
                                    }
                                },
                                onDoubleClick = {
                                    if (!msg.url.isNullOrEmpty()) {
                                        try {
                                            openMessageUrl(context, msg.url)
                                        } catch (_: Exception) {
                                            Toast.makeText(context, "Invalid URL", Toast.LENGTH_SHORT).show()
                                        }
                                    } else {
                                        copyMessageBody(msg)
                                    }
                                }
                            )
                        }
                    }
                }
            } else {
                // ── Message List View (or topic detail messages) ──
                val displayMessages = visibleMessages

                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .fillMaxSize()
                        .onGloballyPositioned { listTopPx = it.positionInWindow().y }
                        .pointerInput(selectionMode) {
                            if (!selectionMode) return@pointerInput
                            detectDragGesturesAfterLongPress(
                                onDragStart = { offset ->
                                    rangeSelectStartY = offset.y
                                    rangeSelectPrevId = rangeSelectStartId
                                },
                                onDrag = { change, dragAmount ->
                                    change.consume()
                                    rangeSelectStartY += dragAmount.y
                                    val fingerY = rangeSelectStartY + listTopPx
                                    val visibleItems = listState.layoutInfo.visibleItemsInfo
                                    val targetItem = visibleItems.lastOrNull { item ->
                                        val itemTop = listTopPx + item.offset
                                        val itemBottom = itemTop + item.size
                                        fingerY >= itemTop && fingerY < itemBottom
                                    } ?: visibleItems.lastOrNull { item ->
                                        listTopPx + item.offset <= fingerY
                                    }
                                    // Range selections are resolved against the list actually on
                                    // screen (topic-filtered), not the global message list, so a
                                    // drag inside a topic can never sweep in other topics' messages.
                                    val rangeAnchor = rangeSelectStartId
                                    if (targetItem != null && targetItem.key is String && rangeAnchor != null) {
                                        val targetId = targetItem.key as String
                                        if (targetId != rangeSelectPrevId) {
                                            rangeSelectPrevId = targetId
                                            selectRange(displayMessages, rangeAnchor, targetId)
                                        }
                                    }
                                },
                                onDragEnd = {
                                    rangeSelectPrevId = null
                                },
                                onDragCancel = {
                                    rangeSelectPrevId = null
                                }
                            )
                        },
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    items(displayMessages, key = { it.id }) { msg ->
                        val dismissState = rememberSwipeToDismissBoxState(
                            confirmValueChange = { value ->
                                when (value) {
                                    SwipeToDismissBoxValue.EndToStart -> {
                                        // Swipe left to delete
                                        scope.launch {
                                            try {
                                                val deleted = MessageStore.delete(context, msg.id)
                                                if (deleted != null) {
                                                    lastDeletedMessage = deleted
                                                }
                                            } catch (e: Exception) {
                                                AppLogger.e("MainScreen", "Delete message failed", e)
                                            }
                                        }
                                        true
                                    }
                                    SwipeToDismissBoxValue.StartToEnd -> {
                                        // Swipe right to flag
                                        scope.launch {
                                            try { MessageStore.toggleFlag(context, msg.id) }
                                            catch (e: Exception) { AppLogger.e("MainScreen", "Toggle flag failed", e) }
                                        }
                                        false // Don't dismiss, just toggle flag
                                    }
                                    else -> false
                                }
                            }
                        )

                        SwipeToDismissBox(
                            state = dismissState,
                            enableDismissFromStartToEnd = true,
                            enableDismissFromEndToStart = true,
                            backgroundContent = {
                                val direction = dismissState.dismissDirection
                                val color = when (direction) {
                                    SwipeToDismissBoxValue.StartToEnd -> MaterialTheme.colorScheme.primary
                                    SwipeToDismissBoxValue.EndToStart -> MaterialTheme.colorScheme.error
                                    else -> Color.Transparent
                                }
                                val icon = when (direction) {
                                    SwipeToDismissBoxValue.StartToEnd -> Icons.Default.Flag
                                    SwipeToDismissBoxValue.EndToStart -> Icons.Default.Delete
                                    else -> Icons.Default.Delete
                                }
                                val alignment = when (direction) {
                                    SwipeToDismissBoxValue.StartToEnd -> Alignment.CenterStart
                                    else -> Alignment.CenterEnd
                                }
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .background(color)
                                        .padding(horizontal = 20.dp),
                                    contentAlignment = alignment
                                ) {
                                    Icon(icon, contentDescription = null, tint = Color.White)
                                }
                            }
                        ) {
                            MessageItem(
                                msg = msg,
                                selectionMode = selectionMode,
                                isSelected = selectedIds.contains(msg.id),
                                isTopicDetail = topicDetailKey != null,
                                onLongClick = {
                                    if (!selectionMode) {
                                        selectionMode = true
                                        selectedIds.add(msg.id)
                                    }
                                    rangeSelectStartId = msg.id
                                },
                                onClick = {
                                    if (selectionMode) {
                                        if (selectedIds.contains(msg.id)) {
                                            selectedIds.remove(msg.id)
                                            if (selectedIds.isEmpty()) exitSelectionMode()
                                        } else {
                                            selectedIds.add(msg.id)
                                        }
                                    } else {
                                        if (!msg.read) {
                                            scope.launch {
                                                    try { MessageStore.markAsRead(context, msg.id) }
                                                    catch (e: Exception) { AppLogger.e("MainScreen", "Mark read failed", e) }
                                                }
                                        }
                                        openMessageDetail(msg)
                                    }
                                },
                                onDoubleClick = {
                                    if (!msg.url.isNullOrEmpty()) {
                                        try {
                                            openMessageUrl(context, msg.url)
                                        } catch (_: Exception) {
                                            Toast.makeText(context, "Invalid URL", Toast.LENGTH_SHORT).show()
                                        }
                                    } else {
                                        copyMessageBody(msg)
                                    }
                                }
                            )
                        }
                    }
                }
            }
            } // AnimatedContent (topicDetail)
        }
    }

    if (showDeleteConfirm) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            title = { Text(i18n("dash_clear_confirm_title")) },
            text = { Text("${i18n("dash_clear_confirm")} (${selectedIds.size})") },
            confirmButton = {
                TextButton(onClick = {
                    val idsToDelete = selectedIds.toList()
                    showDeleteConfirm = false
                    exitSelectionMode()
                    scope.launch {
                        try { MessageStore.deleteByIds(context, idsToDelete) }
                        catch (e: Exception) { AppLogger.e("MainScreen", "Batch delete failed", e) }
                    }
                }) {
                    Text(i18n("confirm"), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteConfirm = false }) {
                    Text(i18n("cancel"))
                }
            }
        )
    }

    if (showClearAllConfirm) {
        val isTopicDetail = topicDetailKey != null
        AlertDialog(
            onDismissRequest = { showClearAllConfirm = false },
            title = { Text(if (isTopicDetail) I18n["clear_topic_messages"] else i18n("clear_all_messages")) },
            text = { Text(if (isTopicDetail) I18n["clear_topic_messages_confirm"] else i18n("dash_clear_confirm")) },
            confirmButton = {
                TextButton(onClick = {
                    showClearAllConfirm = false
                    scope.launch {
                        try {
                            if (isTopicDetail) {
                                val ids = allMessages.filter { (it.topicId ?: "__no_topic__") == topicDetailKey }.map { it.id }
                                MessageStore.deleteByIds(context, ids)
                                topicDetailKey = null
                            } else {
                                MessageStore.deleteAll(context)
                            }
                        } catch (e: Exception) { AppLogger.e("MainScreen", "Clear messages failed", e) }
                    }
                }) {
                    Text(i18n("confirm"), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearAllConfirm = false }) {
                    Text(i18n("cancel"))
                }
            }
        )
    }

    if (showDeleteTopicConfirm && topicDetailKey != null) {
        val topicGroup = groupByTopic(filtered).find { it.key == topicDetailKey }
        AlertDialog(
            onDismissRequest = { showDeleteTopicConfirm = false },
            title = { Text(I18n["delete_topic"]) },
            text = {
                Column {
                    Text("${I18n["delete_topic_dialog_desc"]} \"${topicGroup?.topicDisplayName ?: topicGroup?.topicName ?: ""}\"?")
                    Spacer(Modifier.height(12.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = deleteTopicAlsoServer,
                            onCheckedChange = { deleteTopicAlsoServer = it }
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(I18n["delete_topic_also_server"], fontSize = 13.sp)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val topicId = topicGroup?.topicId
                    showDeleteTopicConfirm = false
                    if (topicId != null) {
                        scope.launch {
                            try {
                                val ids = allMessages.filter { it.topicId == topicId }.map { it.id }
                                MessageStore.deleteByIds(context, ids)
                                if (deleteTopicAlsoServer) {
                                    val api = ApiClient(config.serverUrl, config.jwtToken)
                                    api.deleteTopic(topicId)
                                }
                                topicDetailKey = null
                            } catch (e: Exception) { AppLogger.e("MainScreen", "Delete topic failed", e) }
                        }
                    }
                    deleteTopicAlsoServer = false
                }) {
                    Text(I18n["confirm"], color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteTopicConfirm = false; deleteTopicAlsoServer = false }) {
                    Text(I18n["cancel"])
                }
            }
        )
    }

    // Offline dialog
    val showOfflineDialog = pollService?.showOfflineDialog?.value == true
    if (showOfflineDialog || hasTimedOut) {
        AlertDialog(
            onDismissRequest = {
                // Click outside = enter offline mode
                pollService?.enterOfflineMode()
            },
            title = { Text(i18n("offline_title")) },
            text = { Text(i18n("offline_message")) },
            confirmButton = {
                TextButton(onClick = {
                    pollService?.enterOfflineMode()
                }) {
                    Text(i18n("offline_mode"))
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    pollService?.switchAccount()
                    onOpenSettings()
                }) {
                    Text(i18n("offline_switch"))
                }
            }
        )
    }

    } // else (not detail)
    } // AnimatedContent

    // Undo snackbar host for the detail view, which has no Scaffold of its own. Composed after the
    // AnimatedContent: a Box paints children in composition order, so declared first it sat under
    // the Scaffold's opaque surface and never reached the screen.
    SnackbarHost(
        hostState = snackbarHostState,
        modifier = Modifier.align(Alignment.BottomCenter)
    )
    } // Box (hosts the undo snackbar above list and detail alike)
}

@Composable
private fun EmptyState(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    subtitle: String? = null,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(32.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(
                icon,
                contentDescription = null,
                modifier = Modifier.size(48.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
            )
            Spacer(Modifier.height(16.dp))
            Text(
                title,
                fontSize = 16.sp,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (subtitle != null) {
                Spacer(Modifier.height(8.dp))
                Text(
                    subtitle,
                    fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
private fun MessageItem(
    msg: LocalMessage,
    selectionMode: Boolean,
    isSelected: Boolean,
    isTopicDetail: Boolean = false,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onDoubleClick: () -> Unit,
) {
    val bgColor = when {
        selectionMode && isSelected -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f)
        else -> MaterialTheme.colorScheme.surface
    }

    val levelColor = levelColorFor(msg.level, inBadge = false)
    val bodyPreview = remember(msg.body, msg.format) { previewText(msg.body, msg.format) }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(bgColor)
            .combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick,
                onDoubleClick = onDoubleClick
            )
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.Top
    ) {
        if (selectionMode) {
            Checkbox(
                checked = isSelected,
                onCheckedChange = { onClick() },
                modifier = Modifier.padding(end = 8.dp).size(20.dp)
            )
        } else if (isTopicDetail) {
            if (!msg.read) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(levelColor)
                        .padding(top = 2.dp)
                )
                Spacer(Modifier.width(10.dp))
            } else {
                // Keep read rows aligned with unread rows without showing a dot.
                Spacer(Modifier.width(18.dp))
            }
        } else {
            TopicAvatar(
                topicIcon = msg.topicIcon,
                topicName = msg.topicName,
                topicDisplayName = msg.topicDisplayName,
                size = 36,
                borderColor = levelColor,
            )
            Spacer(Modifier.width(10.dp))
        }

        Column(modifier = Modifier.weight(1f)) {
            // Title + time + flag on the same row
            Row(verticalAlignment = Alignment.CenterVertically) {
                val displayTitle = if (msg.title.isNotBlank()) msg.title else I18n["untitled"]
                Text(
                    displayTitle,
                    fontWeight = if (msg.read) FontWeight.Medium else FontWeight.Black,
                    fontSize = 14.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = if (msg.title.isNotBlank()) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f)
                )
                if (msg.flagged) {
                    Spacer(Modifier.width(4.dp))
                    Icon(
                        Icons.Default.Flag,
                        contentDescription = I18n["flagged"],
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(14.dp)
                    )
                }
                Spacer(Modifier.width(4.dp))
                Text(
                    formatRelativeTime(msg.receivedAt),
                    fontSize = 11.sp,
                    color = if (msg.read) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.primary,
                    fontWeight = if (msg.read) FontWeight.Normal else FontWeight.Black
                )
            }
            if (bodyPreview.isNotBlank()) {
                Spacer(Modifier.height(2.dp))
                Text(
                    bodyPreview,
                    fontSize = 13.sp,
                    fontWeight = if (msg.read) FontWeight.Normal else FontWeight.ExtraBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    color = if (msg.read) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface
                )
            }

            // Extended fields: tags, url, attachment
            val parsedTags: List<String> = remember(msg.tags) {
                try {
                    if (msg.tags != null && msg.tags != "[]") {
                        com.google.gson.Gson().fromJson(msg.tags, object : com.google.gson.reflect.TypeToken<List<String>>() {}.type)
                    } else emptyList()
                } catch (_: Exception) { emptyList() }
            }
            val hasExtendedFields = parsedTags.isNotEmpty() || msg.url != null || msg.attachment != null
            if (hasExtendedFields) {
                Spacer(Modifier.height(4.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    if (msg.url != null) {
                        Text("🔗", fontSize = 11.sp)
                    }
                    if (msg.attachment != null) {
                        Text("📎", fontSize = 11.sp)
                    }
                    parsedTags.forEach { tag ->
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            border = androidx.compose.foundation.BorderStroke(
                                0.5.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.3f)
                            )
                        ) {
                            Text(
                                tag,
                                fontSize = 10.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 5.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
private fun MessageCard(
    msg: LocalMessage,
    selectionMode: Boolean,
    isSelected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onDoubleClick: () -> Unit,
) {
    val levelColor = levelColorFor(msg.level, inBadge = false)

    val cardBg = when {
        selectionMode && isSelected -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f)
        else -> MaterialTheme.colorScheme.surface
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick,
                onDoubleClick = onDoubleClick
            ),
        shape = RoundedCornerShape(12.dp),
        color = cardBg,
        tonalElevation = if (!msg.read) 2.dp else 0.dp,
        border = if (!msg.read) {
            androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.2f))
        } else {
            androidx.compose.foundation.BorderStroke(0.5.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.1f))
        }
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp)
        ) {
            // Left accent bar + header row: avatar, topic name, time
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (!msg.read) {
                    Box(
                        modifier = Modifier
                            .width(3.dp)
                            .height(40.dp)
                            .clip(RoundedCornerShape(2.dp))
                            .background(MaterialTheme.colorScheme.primary)
                    )
                    Spacer(Modifier.width(10.dp))
                }

                if (selectionMode) {
                    Checkbox(
                        checked = isSelected,
                        onCheckedChange = { onClick() },
                        modifier = Modifier.padding(end = 8.dp).size(20.dp)
                    )
                } else {
                    TopicAvatar(
                        topicIcon = msg.topicIcon,
                        topicName = msg.topicName,
                        topicDisplayName = msg.topicDisplayName,
                        size = 40,
                        borderColor = levelColor,
                    )
                    Spacer(Modifier.width(12.dp))
                }

                // Title + topic name
                Column(modifier = Modifier.weight(1f)) {
                    val displayTitle = if (msg.title.isNotBlank()) msg.title else I18n["untitled"]
                    Text(
                        displayTitle,
                        fontWeight = if (msg.read) FontWeight.Medium else FontWeight.Bold,
                        fontSize = 15.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        color = if (msg.title.isNotBlank()) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    val topicName = msg.topicDisplayName ?: msg.topicName
                    if (!topicName.isNullOrEmpty()) {
                        Text(
                            topicName,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                Spacer(Modifier.width(8.dp))

                // Time + flag
                Column(
                    horizontalAlignment = Alignment.End,
                    verticalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.heightIn(min = 36.dp)
                ) {
                    Text(
                        formatRelativeTime(msg.receivedAt),
                        fontSize = 11.sp,
                        color = if (msg.read) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.primary,
                        fontWeight = if (msg.read) FontWeight.Normal else FontWeight.Bold
                    )
                    if (msg.flagged) {
                        Spacer(Modifier.weight(1f))
                        Icon(
                            Icons.Default.Flag,
                            contentDescription = I18n["flagged"],
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(14.dp)
                        )
                    }
                }
            }

            // Full-width body content
            Spacer(Modifier.height(8.dp))
            val format = msg.format ?: "text"
            when (format) {
                "markdown" -> MarkdownText(
                    body = msg.body,
                    maxLines = 20
                )
                // html and json were offered by the composer and rendered in the detail screen
                // but fell through to plain text here, so a sent JSON payload looked like a wall
                // of text in the list. Show the body as-is, monospaced for json.
                "json" -> Text(
                    msg.body,
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Normal,
                    color = MaterialTheme.colorScheme.onSurfaceVariant

                )
                else -> Text(
                    msg.body,
                    fontSize = 13.sp,
                    fontWeight = if (msg.read) FontWeight.Normal else FontWeight.SemiBold,
                    color = if (msg.read) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface
                )
            }

            // Tags as chips
            val parsedTags: List<String> = remember(msg.tags) {
                try {
                    if (msg.tags != null && msg.tags != "[]") {
                        com.google.gson.Gson().fromJson(msg.tags, object : com.google.gson.reflect.TypeToken<List<String>>() {}.type)
                    } else emptyList()
                } catch (_: Exception) { emptyList() }
            }
            val hasExtendedFields = parsedTags.isNotEmpty() || msg.url != null || msg.attachment != null
            if (hasExtendedFields) {
                Spacer(Modifier.height(8.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    if (msg.url != null) {
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.3f)
                        ) {
                            Text(
                                "🔗 Link",
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp)
                            )
                        }
                    }
                    if (msg.attachment != null) {
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.3f)
                        ) {
                            Text(
                                "📎 File",
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.tertiary,
                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp)
                            )
                        }
                    }
                    parsedTags.forEach { tag ->
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            border = androidx.compose.foundation.BorderStroke(
                                0.5.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.3f)
                            )
                        ) {
                            Text(
                                tag,
                                fontSize = 10.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

// ── Skeleton Loading ──

private val SkeletonBase = Color(0xFFE0E0E0)
private val SkeletonHighlight = Color(0xFFF5F5F5)

@Composable
private fun shimmerBrush(): Brush {
    val infiniteTransition = rememberInfiniteTransition(label = "shimmer")
    val shimmerX by infiniteTransition.animateFloat(
        initialValue = -300f,
        targetValue = 1200f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1200, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "shimmerX",
    )
    return Brush.linearGradient(
        colors = listOf(SkeletonBase, SkeletonHighlight, SkeletonBase),
        start = Offset(shimmerX, 0f),
        end = Offset(shimmerX + 300f, 0f),
    )
}

@Composable
private fun SkeletonBox(
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(4.dp),
) {
    Box(
        modifier = modifier
            .clip(shape)
            .background(shimmerBrush())
    )
}

@Composable
private fun SkeletonMessageItem() {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.Top
    ) {
        // Avatar placeholder (circular)
        SkeletonBox(
            modifier = Modifier.size(36.dp),
            shape = CircleShape,
        )
        Spacer(Modifier.width(10.dp))

        Column(modifier = Modifier.weight(1f)) {
            // Title line placeholder
            SkeletonBox(
                modifier = Modifier
                    .fillMaxWidth(0.65f)
                    .height(14.dp),
                shape = RoundedCornerShape(4.dp),
            )
            Spacer(Modifier.height(6.dp))
            // Body line placeholder
            SkeletonBox(
                modifier = Modifier
                    .fillMaxWidth(0.9f)
                    .height(12.dp),
                shape = RoundedCornerShape(4.dp),
            )
            Spacer(Modifier.height(4.dp))
            SkeletonBox(
                modifier = Modifier
                    .fillMaxWidth(0.5f)
                    .height(12.dp),
                shape = RoundedCornerShape(4.dp),
            )
        }

        Spacer(Modifier.width(8.dp))

        // Time placeholder
        SkeletonBox(
            modifier = Modifier
                .width(40.dp)
                .height(11.dp),
            shape = RoundedCornerShape(4.dp),
        )
    }
}

@Composable
private fun SkeletonTopicItem() {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Topic avatar placeholder
        SkeletonBox(
            modifier = Modifier.size(40.dp),
            shape = CircleShape,
        )
        Spacer(Modifier.width(12.dp))

        Column(modifier = Modifier.weight(1f)) {
            // Topic name placeholder
            SkeletonBox(
                modifier = Modifier
                    .fillMaxWidth(0.45f)
                    .height(14.dp),
                shape = RoundedCornerShape(4.dp),
            )
            Spacer(Modifier.height(6.dp))
            // Preview text placeholder
            SkeletonBox(
                modifier = Modifier
                    .fillMaxWidth(0.75f)
                    .height(12.dp),
                shape = RoundedCornerShape(4.dp),
            )
        }

        Spacer(Modifier.width(8.dp))
        // Time placeholder
        SkeletonBox(
            modifier = Modifier
                .width(40.dp)
                .height(11.dp),
            shape = RoundedCornerShape(4.dp),
        )
    }
}

@Composable
private fun SkeletonCardItem() {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 0.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalAlignment = Alignment.Top
        ) {
            SkeletonBox(
                modifier = Modifier.size(40.dp),
                shape = CircleShape,
            )
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                SkeletonBox(
                    modifier = Modifier
                        .fillMaxWidth(0.6f)
                        .height(15.dp),
                    shape = RoundedCornerShape(4.dp),
                )
                Spacer(Modifier.height(6.dp))
                SkeletonBox(
                    modifier = Modifier
                        .fillMaxWidth(0.9f)
                        .height(12.dp),
                    shape = RoundedCornerShape(4.dp),
                )
                Spacer(Modifier.height(4.dp))
                SkeletonBox(
                    modifier = Modifier
                        .fillMaxWidth(0.7f)
                        .height(12.dp),
                    shape = RoundedCornerShape(4.dp),
                )
            }
            Spacer(Modifier.width(8.dp))
            SkeletonBox(
                modifier = Modifier
                    .width(40.dp)
                    .height(11.dp),
                shape = RoundedCornerShape(4.dp),
            )
        }
    }
}

@Composable
private fun SkeletonLoading(
    itemCount: Int = 6,
    isTopicView: Boolean = false,
    isCardView: Boolean = false,
) {
    LazyColumn(modifier = Modifier.fillMaxSize()) {
        items(itemCount) {
            when {
                isTopicView -> SkeletonTopicItem()
                isCardView -> SkeletonCardItem()
                else -> SkeletonMessageItem()
            }
        }
    }
}


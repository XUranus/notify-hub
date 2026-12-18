package com.notifyhub.client.ui

import android.graphics.BitmapFactory
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.notifyhub.client.Constants
import com.notifyhub.client.R
import com.notifyhub.client.data.ClientConfig
import com.notifyhub.client.data.ConfigStore
import com.notifyhub.client.data.i18n
import kotlinx.coroutines.delay

private sealed class LoginResult {
    data class Success(val config: ClientConfig) : LoginResult()
    data class Error(val message: String) : LoginResult()
}

private const val MIN_LOGIN_ANIMATION_MS = 650L

@Composable
fun ConfigScreen(
    onSaved: (ClientConfig) -> Unit,
    onScanQr: () -> Unit,
    qrData: QrConnectData? = null,
    onQrDataConsumed: () -> Unit = {}
) {
    val context = LocalContext.current
    val config = remember { ConfigStore.load(context) }

    var serverUrl by remember { mutableStateOf(config.serverUrl) }
    var username by remember { mutableStateOf(config.username) }
    var password by remember { mutableStateOf(config.password) }
    var clientName by remember { mutableStateOf(config.clientName.ifBlank { android.os.Build.MODEL }) }
    var showPassword by remember { mutableStateOf(false) }
    var isLoading by remember { mutableStateOf(false) }
    var showAdvanced by remember { mutableStateOf(false) }
    var entered by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { entered = true }

    // Track login result with a short minimum animation duration so progress is visible.
    var loginResult by remember { mutableStateOf<LoginResult?>(null) }
    var loginStartTime by remember { mutableLongStateOf(0L) }

    LaunchedEffect(loginResult) {
        val result = loginResult ?: return@LaunchedEffect
        val elapsed = System.currentTimeMillis() - loginStartTime
        val remaining = MIN_LOGIN_ANIMATION_MS - elapsed
        if (remaining > 0) delay(remaining)

        isLoading = false
        when (result) {
            is LoginResult.Success -> onSaved(result.config)
            is LoginResult.Error -> Toast.makeText(context, result.message, Toast.LENGTH_LONG).show()
        }
        loginResult = null
    }

    // QR auto-connect — uses ConnectHelper to avoid coroutine scope cancellation
    LaunchedEffect(qrData) {
        if (qrData?.jwt != null) {
            val qrServerUrl = qrData.serverUrl
            val qrJwt = qrData.jwt
            val deviceUuid = config.clientUuid
            val deviceName = clientName.ifBlank { android.os.Build.MODEL }

            isLoading = true
            loginStartTime = System.currentTimeMillis()
            onQrDataConsumed()

            ConnectHelper.connectWithJwt(
                context = context,
                serverUrl = qrServerUrl,
                jwt = qrJwt,
                clientUuid = deviceUuid,
                clientName = deviceName,
                onSuccess = { newConfig -> loginResult = LoginResult.Success(newConfig) },
                onError = { msg -> loginResult = LoginResult.Error(msg) }
            )
        } else if (qrData != null) {
            username = qrData.username
            password = qrData.password
            onQrDataConsumed()
        }
    }

    // Manual login — uses ConnectHelper
    var loginTrigger by remember { mutableIntStateOf(0) }

    LaunchedEffect(loginTrigger) {
        if (loginTrigger == 0) return@LaunchedEffect

        isLoading = true
        loginStartTime = System.currentTimeMillis()
        ConnectHelper.connectWithCredentials(
            context = context,
            serverUrl = serverUrl.trim(),
            username = username.trim(),
            password = password.trim(),
            clientUuid = config.clientUuid,
            clientName = clientName.ifBlank { android.os.Build.MODEL },
            onSuccess = { newConfig -> loginResult = LoginResult.Success(newConfig) },
            onError = { msg -> loginResult = LoginResult.Error(msg) }
        )
    }

    val logoBitmap = remember {
        val opts = BitmapFactory.Options().apply { inSampleSize = 2 }
        BitmapFactory.decodeResource(context.resources, R.drawable.logo, opts)?.asImageBitmap()
    }

    val glowColor = MaterialTheme.colorScheme.primaryContainer
    val bgColor = MaterialTheme.colorScheme.background
    val logoShape = RoundedCornerShape(22.dp)
    val cardShape = RoundedCornerShape(24.dp)
    val fieldShape = RoundedCornerShape(14.dp)
    val cardBorderColor by animateColorAsState(
        targetValue = if (isLoading) MaterialTheme.colorScheme.primary
        else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
        animationSpec = tween(220),
        label = "loginCardBorder"
    )
    val cardElevation by animateDpAsState(
        targetValue = if (isLoading) 10.dp else 3.dp,
        animationSpec = tween(220),
        label = "loginCardElevation"
    )

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(bgColor)
            .drawBehind {
                drawRect(
                    brush = Brush.radialGradient(
                        colors = listOf(glowColor.copy(alpha = 0.65f), Color.Transparent),
                        center = Offset(size.width / 2f, 0f),
                        radius = size.width * 0.95f
                    )
                )
            }
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 28.dp),
        contentAlignment = Alignment.TopCenter
    ) {
        Column(
            modifier = Modifier.widthIn(max = 400.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            AnimatedVisibility(
                visible = entered,
                enter = fadeIn(tween(420)) + slideInVertically(tween(420)) { it / 4 }
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    if (logoBitmap != null) {
                        Image(
                            bitmap = logoBitmap,
                            contentDescription = "NotifyHub",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .size(78.dp)
                                .shadow(12.dp, logoShape)
                                .clip(logoShape)
                        )
                    }
                    Spacer(Modifier.height(12.dp))
                    Text(
                        text = i18n("app_name"),
                        style = MaterialTheme.typography.headlineMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                        textAlign = TextAlign.Center
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = i18n("config_login_subtitle"),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                }
            }

            Spacer(Modifier.height(22.dp))

            AnimatedVisibility(
                visible = entered,
                enter = fadeIn(tween(500, delayMillis = 60)) + slideInVertically(tween(500, delayMillis = 60)) { it / 5 }
            ) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = cardShape,
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, cardBorderColor),
                    shadowElevation = cardElevation
                ) {
                    Box {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 20.dp, end = 20.dp, top = 22.dp, bottom = 18.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Text(
                                text = i18n("config_login_title"),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface
                            )

                            // Server URL
                            OutlinedTextField(
                                value = serverUrl,
                                onValueChange = { serverUrl = it },
                                label = { Text(i18n("config_server_url")) },
                                placeholder = { Text(Constants.DEFAULT_SERVER_URL) },
                                leadingIcon = {
                                    Icon(
                                        Icons.Default.Language,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                },
                                modifier = Modifier.fillMaxWidth(),
                                enabled = !isLoading,
                                singleLine = true,
                                shape = fieldShape
                            )
                            if (serverUrl.trim().startsWith("http://")) {
                                Text(
                                    i18n("config_cleartext_warning"),
                                    fontSize = 12.sp,
                                    color = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.padding(start = 4.dp)
                                )
                            }

                            // Username
                            OutlinedTextField(
                                value = username,
                                onValueChange = { username = it },
                                label = { Text(i18n("config_username")) },
                                placeholder = { Text("admin@example.com") },
                                leadingIcon = {
                                    Icon(
                                        Icons.Default.Person,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                },
                                modifier = Modifier.fillMaxWidth(),
                                enabled = !isLoading,
                                singleLine = true,
                                shape = fieldShape
                            )

                            // Password
                            OutlinedTextField(
                                value = password,
                                onValueChange = { password = it },
                                label = { Text(i18n("config_password")) },
                                leadingIcon = {
                                    Icon(
                                        Icons.Default.Lock,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                },
                                modifier = Modifier.fillMaxWidth(),
                                enabled = !isLoading,
                                singleLine = true,
                                shape = fieldShape,
                                visualTransformation = if (showPassword) VisualTransformation.None
                                    else PasswordVisualTransformation(),
                                trailingIcon = {
                                    IconButton(onClick = { showPassword = !showPassword }, enabled = !isLoading) {
                                        Icon(
                                            if (showPassword) Icons.Default.Visibility else Icons.Default.VisibilityOff,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                            )

                            Spacer(Modifier.height(2.dp))

                            // Login button with animated loading state
                            Button(
                                onClick = {
                                    if (isLoading) return@Button
                                    if (serverUrl.isBlank()) {
                                        Toast.makeText(context, i18n("config_err_server"), Toast.LENGTH_SHORT).show()
                                        return@Button
                                    }
                                    if (!serverUrl.startsWith("http://") && !serverUrl.startsWith("https://")) {
                                        Toast.makeText(context, i18n("config_err_server"), Toast.LENGTH_SHORT).show()
                                        return@Button
                                    }
                                    if (username.isBlank() || password.isBlank()) {
                                        Toast.makeText(context, i18n("settings_err_required"), Toast.LENGTH_SHORT).show()
                                        return@Button
                                    }
                                    loginTrigger++
                                },
                                enabled = !isLoading,
                                modifier = Modifier.fillMaxWidth().height(48.dp),
                                shape = fieldShape,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = MaterialTheme.colorScheme.primary,
                                    contentColor = MaterialTheme.colorScheme.onPrimary,
                                    disabledContainerColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.85f),
                                    disabledContentColor = MaterialTheme.colorScheme.onPrimary
                                )
                            ) {
                                if (isLoading) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(16.dp),
                                        strokeWidth = 2.dp,
                                        color = MaterialTheme.colorScheme.onPrimary
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Text(i18n("config_connecting"))
                                } else {
                                    Icon(
                                        Icons.AutoMirrored.Filled.ArrowForward,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Text(i18n("config_connect"))
                                }
                            }

                            // Scan QR Code
                            OutlinedButton(
                                onClick = onScanQr,
                                enabled = !isLoading,
                                modifier = Modifier.fillMaxWidth().height(46.dp),
                                shape = fieldShape
                            ) {
                                Icon(Icons.Default.QrCodeScanner, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text(i18n("config_scan_qr"))
                            }

                            // Advanced Options toggle (device name)
                            TextButton(
                                onClick = { showAdvanced = !showAdvanced },
                                enabled = !isLoading,
                                modifier = Modifier.fillMaxWidth(),
                                contentPadding = PaddingValues(vertical = 0.dp, horizontal = 16.dp)
                            ) {
                                Icon(
                                    if (showAdvanced) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(Modifier.width(4.dp))
                                Text(i18n("compose_advanced"), fontSize = 12.sp)
                            }

                            AnimatedVisibility(
                                visible = showAdvanced,
                                enter = expandVertically(),
                                exit = shrinkVertically()
                            ) {
                                OutlinedTextField(
                                    value = clientName,
                                    onValueChange = { clientName = it },
                                    label = { Text(i18n("config_device_name")) },
                                    placeholder = { Text(android.os.Build.MODEL) },
                                    modifier = Modifier.fillMaxWidth(),
                                    enabled = !isLoading,
                                    singleLine = true,
                                    shape = fieldShape
                                )
                            }
                        }

                        if (isLoading) {
                            LinearProgressIndicator(
                                modifier = Modifier
                                    .align(Alignment.TopCenter)
                                    .fillMaxWidth()
                                    .height(3.dp),
                                color = MaterialTheme.colorScheme.primary,
                                trackColor = Color.Transparent
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(24.dp))
        }
    }
}

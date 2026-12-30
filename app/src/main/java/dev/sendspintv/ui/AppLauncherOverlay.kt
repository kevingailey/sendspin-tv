package dev.sendspintv.ui

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class LaunchableApp(
    val packageName: String,
    val label: String,
    val icon: ImageBitmap?,
    val launchIntent: Intent,
)

private object AppLauncherCache {
    @Volatile
    var cachedSignature: Set<String>? = null
    @Volatile
    var cachedApps: List<LaunchableApp>? = null
}

/**
 * On-demand D-Pad app launcher & settings shortcut opened by pressing Back.
 * Keeps the main Now Playing screen completely uncluttered.
 */
@Composable
fun AppLauncherOverlay(
    onLaunchApp: (LaunchableApp) -> Unit,
    onOpenSendspinSetup: () -> Unit,
    onOpenAndroidSettings: () -> Unit,
) {
    val context = LocalContext.current
    var apps by remember { mutableStateOf(AppLauncherCache.cachedApps) }
    val settingsFocus = remember { FocusRequester() }
    val firstAppFocus = remember { FocusRequester() }

    LaunchedEffect(Unit) {
        val loaded = withContext(Dispatchers.IO) {
            loadInstalledAppsCached(context)
        }
        apps = loaded
    }

    LaunchedEffect(apps) {
        val list = apps ?: return@LaunchedEffect
        try {
            if (list.isNotEmpty()) {
                firstAppFocus.requestFocus()
            } else {
                settingsFocus.requestFocus()
            }
        } catch (_: Exception) {
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xE006070B))
            .padding(horizontal = 64.dp, vertical = 44.dp),
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // Header row: Apps title + Sendspin Setup & TV Settings shortcuts
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column {
                    Text(
                        text = "Apps",
                        color = Color(0xFFF4F5F8),
                        fontSize = 30.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "Press Back to return to Now Playing",
                        color = Color(0xFF747D90),
                        fontSize = 14.sp,
                    )
                }

                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    HeaderShortcutButton(
                        label = "Sendspin Setup",
                        onClick = onOpenSendspinSetup,
                    )
                    HeaderShortcutButton(
                        label = "TV Settings",
                        onClick = onOpenAndroidSettings,
                        modifier = Modifier.focusRequester(settingsFocus),
                    )
                }
            }

            Spacer(modifier = Modifier.height(28.dp))

            val loadedApps = apps
            when {
                loadedApps == null -> {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text(
                            text = "Loading apps…",
                            color = Color(0xFF8C95A8),
                            fontSize = 18.sp,
                        )
                    }
                }
                loadedApps.isEmpty() -> {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text(
                            text = "No other apps found",
                            color = Color(0xFF8C95A8),
                            fontSize = 18.sp,
                        )
                    }
                }
                else -> {
                    LazyVerticalGrid(
                        columns = GridCells.Fixed(5),
                        contentPadding = PaddingValues(vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(18.dp),
                        verticalArrangement = Arrangement.spacedBy(18.dp),
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        itemsIndexed(
                            items = loadedApps,
                            key = { _, app -> app.packageName },
                        ) { index, app ->
                            AppTile(
                                app = app,
                                onClick = { onLaunchApp(app) },
                                modifier = if (index == 0) {
                                    Modifier.focusRequester(firstAppFocus)
                                } else {
                                    Modifier
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HeaderShortcutButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(12.dp)
    Box(
        modifier = modifier
            .clip(shape)
            .background(if (focused) Color(0xFF2D4C8E) else Color(0xFF151924))
            .border(
                width = if (focused) 2.dp else 1.dp,
                color = if (focused) Color(0xFFA9C5FF) else Color.White.copy(alpha = 0.12f),
                shape = shape,
            )
            .onFocusChanged { focused = it.isFocused }
            .focusable()
            .clickable(onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = if (focused) Color.White else Color(0xFFD2D8E6),
            fontSize = 16.sp,
            fontWeight = FontWeight.Medium,
        )
    }
}

@Composable
private fun AppTile(
    app: LaunchableApp,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(16.dp)
    Column(
        modifier = modifier
            .clip(shape)
            .background(if (focused) Color(0xFF1D2638) else Color(0xFF11141D))
            .border(
                width = if (focused) 2.dp else 1.dp,
                color = if (focused) Color(0xFF8AB4FF) else Color.White.copy(alpha = 0.07f),
                shape = shape,
            )
            .onFocusChanged { focused = it.isFocused }
            .focusable()
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 18.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        if (app.icon != null) {
            Image(
                bitmap = app.icon,
                contentDescription = app.label,
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .size(56.dp)
                    .clip(RoundedCornerShape(12.dp)),
            )
        } else {
            Box(
                modifier = Modifier
                    .size(56.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color(0xFF1F2636)),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = app.label.take(1).uppercase(),
                    color = Color(0xFFD8E0F0),
                    fontSize = 24.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
        Spacer(modifier = Modifier.height(12.dp))
        Text(
            text = app.label,
            color = if (focused) Color.White else Color(0xFFC8D0DF),
            fontSize = 15.sp,
            fontWeight = if (focused) FontWeight.Medium else FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
        )
    }
}

private fun loadInstalledAppsCached(context: Context): List<LaunchableApp> {
    val pm = context.packageManager
    val selfPackage = context.packageName
    val currentPackages = LinkedHashSet<String>()
    for (category in arrayOf(Intent.CATEGORY_LEANBACK_LAUNCHER, Intent.CATEGORY_LAUNCHER)) {
        val query = Intent(Intent.ACTION_MAIN).addCategory(category)
        for (info in pm.queryIntentActivities(query, PackageManager.MATCH_ALL)) {
            val pkg = info.activityInfo?.packageName ?: continue
            if (pkg != selfPackage) currentPackages.add(pkg)
        }
    }
    val existing = AppLauncherCache.cachedApps
    if (existing != null && AppLauncherCache.cachedSignature == currentPackages) {
        return existing
    }
    val fresh = loadInstalledApps(context)
    AppLauncherCache.cachedSignature = currentPackages
    AppLauncherCache.cachedApps = fresh
    return fresh
}

private fun loadInstalledApps(context: Context): List<LaunchableApp> {
    val pm = context.packageManager
    val selfPackage = context.packageName
    val seen = LinkedHashMap<String, LaunchableApp>()

    fun collectForCategory(category: String) {
        val query = Intent(Intent.ACTION_MAIN).addCategory(category)
        val activities = pm.queryIntentActivities(query, PackageManager.MATCH_ALL)
        for (info in activities) {
            val pkg = info.activityInfo?.packageName ?: continue
            if (pkg == selfPackage || pkg in seen) continue
            val launchIntent = pm.getLeanbackLaunchIntentForPackage(pkg)
                ?: pm.getLaunchIntentForPackage(pkg)
                ?: continue
            launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

            val label = info.loadLabel(pm)?.toString()?.trim().orEmpty().ifEmpty { pkg }
            val iconBitmap = try {
                drawableToImageBitmap(info.loadIcon(pm), sizePx = 128)
            } catch (_: Exception) {
                null
            }
            seen[pkg] = LaunchableApp(
                packageName = pkg,
                label = label,
                icon = iconBitmap,
                launchIntent = launchIntent,
            )
        }
    }

    // Prefer TV Leanback apps first, then standard launcher apps (for LineageOS/sideloaded apps)
    collectForCategory(Intent.CATEGORY_LEANBACK_LAUNCHER)
    collectForCategory(Intent.CATEGORY_LAUNCHER)

    return seen.values.sortedBy { it.label.lowercase() }
}

private fun drawableToImageBitmap(drawable: Drawable, sizePx: Int): ImageBitmap {
    val bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    drawable.setBounds(0, 0, sizePx, sizePx)
    drawable.draw(canvas)
    return bitmap.asImageBitmap()
}

package me.rerere.rikkahub.ui.components.richtext

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.webkit.JavascriptInterface
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.ui.toast.ToastType
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.components.richtext.preview.INLINE_PREVIEW_BRIDGE_NAME
import me.rerere.rikkahub.ui.components.richtext.preview.INLINE_PREVIEW_CSP
import me.rerere.rikkahub.ui.components.richtext.preview.InlinePreviewBox
import me.rerere.rikkahub.ui.components.richtext.preview.InlinePreviewBridge
import me.rerere.rikkahub.ui.components.richtext.preview.InlinePreviewFrame
import me.rerere.rikkahub.ui.components.richtext.preview.InlinePreviewHeightState
import me.rerere.rikkahub.ui.components.richtext.preview.InlinePreviewLoading
import me.rerere.rikkahub.ui.components.richtext.preview.InlinePreviewWebState
import me.rerere.rikkahub.ui.components.richtext.preview.InlinePreviewWebView
import me.rerere.rikkahub.ui.components.richtext.preview.newPreviewOrigin
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.utils.escapeHtml
import me.rerere.rikkahub.utils.exportImage
import me.rerere.rikkahub.utils.toCssHex
import me.rerere.ui.webview.WEB_VIEW_ASSET_URL

@Stable
class MermaidPreviewController {
    internal var exportAction: (() -> Unit)? = null

    fun export() {
        exportAction?.invoke()
    }
}

/** Compatibility entry point for debug/demo screens; the chat uses the stateful overload. */
@Composable
fun Mermaid(
    code: String,
    modifier: Modifier = Modifier,
) {
    InlinePreviewFrame(
        previewLanguage = "mermaid",
        code = code,
        complete = true,
    ) { heightState, _ ->
        Mermaid(
            code = code,
            complete = true,
            heightState = heightState,
            modifier = modifier,
            controller = null,
        )
    }
}

@Composable
internal fun Mermaid(
    code: String,
    complete: Boolean,
    heightState: InlinePreviewHeightState,
    modifier: Modifier = Modifier,
    controller: MermaidPreviewController? = null,
) {
    if (!complete) {
        InlinePreviewBox(heightState, modifier) {
            InlinePreviewLoading(streaming = true, modifier = Modifier.fillMaxSize())
        }
        return
    }

    val colorScheme = MaterialTheme.colorScheme
    val context = LocalContext.current
    val activity = LocalActivity.current
    val toaster = LocalToaster.current

    val scope = rememberCoroutineScope()
    val jsInterface = remember(activity, context, toaster, scope) {
        MermaidInterface(
            onExportImage = { base64Image ->
                scope.launch {
                    val bitmap = withContext(Dispatchers.Default) {
                        decodeMermaidBitmap(base64Image)
                    }
                    val saved = if (bitmap != null && activity != null) {
                        try {
                            context.exportImage(
                                activity,
                                bitmap,
                                "mermaid_${System.currentTimeMillis()}.png"
                            )
                        } finally {
                            bitmap.recycle()
                        }
                    } else {
                        bitmap?.recycle()
                        false
                    }
                    toaster.show(
                        context.getString(
                            if (saved) R.string.mermaid_export_success
                            else R.string.mermaid_export_failed
                        ),
                        type = if (saved) ToastType.Success else ToastType.Error
                    )
                }
            }
        )
    }

    val html = remember(code, colorScheme) { buildMermaidHtml(code, colorScheme) }
    val bridge = remember(heightState) {
        InlinePreviewBridge(
            onContentHeight = { heightDp -> heightState.submit(heightDp.dp) },
        )
    }
    DisposableEffect(bridge) {
        onDispose { bridge.dispose() }
    }
    val state = remember(html, bridge, jsInterface) {
        InlinePreviewWebState(
            html = html,
            interfaces = mapOf(
                INLINE_PREVIEW_BRIDGE_NAME to bridge,
                "AndroidInterface" to jsInterface,
            ),
            baseUrl = newPreviewOrigin(),
        )
    }
    DisposableEffect(controller, state) {
        controller?.exportAction = {
            state.webView?.evaluateJavascript("exportSvgToPng();", null)
        }
        onDispose {
            if (controller?.exportAction != null) controller.exportAction = null
        }
    }

    InlinePreviewBox(heightState, modifier) { webModifier ->
        InlinePreviewWebView(state, webModifier)
    }
}

internal const val MAX_MERMAID_EXPORT_BYTES = 20 * 1024 * 1024
internal const val MAX_MERMAID_EXPORT_DIMENSION = 8192
internal const val MAX_MERMAID_EXPORT_PIXELS = 16_000_000L
internal const val MAX_MERMAID_EXPORT_BASE64_CHARS =
    ((MAX_MERMAID_EXPORT_BYTES + 2) / 3) * 4

internal fun isMermaidBase64LengthAllowed(length: Int): Boolean =
    length in 1..MAX_MERMAID_EXPORT_BASE64_CHARS

internal fun isMermaidImageSizeAllowed(byteCount: Int, width: Int, height: Int): Boolean {
    if (byteCount <= 0 || byteCount > MAX_MERMAID_EXPORT_BYTES) return false
    if (width <= 0 || height <= 0) return false
    if (width > MAX_MERMAID_EXPORT_DIMENSION || height > MAX_MERMAID_EXPORT_DIMENSION) return false
    return width.toLong() * height.toLong() <= MAX_MERMAID_EXPORT_PIXELS
}

internal fun decodeMermaidBitmap(base64Image: String): Bitmap? {
    if (base64Image.isBlank() || !isMermaidBase64LengthAllowed(base64Image.length)) return null
    val imageBytes = runCatching {
        Base64.decode(base64Image, Base64.DEFAULT)
    }.getOrNull() ?: return null
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(imageBytes, 0, imageBytes.size, bounds)
    if (!isMermaidImageSizeAllowed(imageBytes.size, bounds.outWidth, bounds.outHeight)) {
        return null
    }
    return runCatching {
        BitmapFactory.decodeByteArray(imageBytes, 0, imageBytes.size)
    }.getOrNull()
}

private class MermaidInterface(
    private val onExportImage: (String) -> Unit
) {
    @JavascriptInterface
    fun exportImage(base64Image: String) {
        Handler(Looper.getMainLooper()).post { onExportImage(base64Image) }
    }
}

internal fun buildMermaidHtml(
    code: String,
    colorScheme: ColorScheme,
): String {
    val primaryColor = colorScheme.primaryContainer.toCssHex()
    val secondaryColor = colorScheme.secondaryContainer.toCssHex()
    val tertiaryColor = colorScheme.tertiaryContainer.toCssHex()
    val background = colorScheme.background.toCssHex()
    val surface = colorScheme.surface.toCssHex()
    val onPrimary = colorScheme.onPrimaryContainer.toCssHex()
    val onSecondary = colorScheme.onSecondaryContainer.toCssHex()
    val onTertiary = colorScheme.onTertiaryContainer.toCssHex()
    val onBackground = colorScheme.onBackground.toCssHex()
    val errorColor = colorScheme.error.toCssHex()
    val onErrorColor = colorScheme.onError.toCssHex()

    return """
        <!DOCTYPE html>
        <html>
        <head>
            <meta charset="UTF-8">
            <meta name="viewport" content="width=1024">
            <meta http-equiv="Content-Security-Policy" content="$INLINE_PREVIEW_CSP">
            <script src="${WEB_VIEW_ASSET_URL}/html/mermaid.min.js"></script>
            <style>
                body {
                    margin: 0;
                    padding: 0;
                    display: flex;
                    justify-content: center;
                    background-color: ${background};
                }
                .mermaid {
                    padding: 8px;
                    width: fit-content;
                    min-width: 100%;
                }
                .mermaid svg {
                    background: transparent !important;
                }
            </style>
        </head>
        <body>
            <pre class="mermaid">
                ${code.escapeHtml()}
            </pre>
            <script>
              mermaid.initialize({
                    startOnLoad: true,
                    theme: 'base',
                    themeVariables: {
                        primaryColor: '${primaryColor}',
                        primaryTextColor: '${onPrimary}',
                        primaryBorderColor: '${primaryColor}',

                        secondaryColor: '${secondaryColor}',
                        secondaryTextColor: '${onSecondary}',
                        secondaryBorderColor: '${secondaryColor}',

                        tertiaryColor: '${tertiaryColor}',
                        tertiaryTextColor: '${onTertiary}',
                        tertiaryBorderColor: '${tertiaryColor}',

                        background: '${background}',
                        mainBkg: '${primaryColor}',
                        secondBkg: '${secondaryColor}',

                        lineColor: '${onBackground}',
                        textColor: '${onBackground}',

                        nodeBkg: '${surface}',
                        nodeBorder: '${primaryColor}',
                        clusterBkg: '${surface}',
                        clusterBorder: '${primaryColor}',

                        actorBorder: '${primaryColor}',
                        actorBkg: '${surface}',
                        actorTextColor: '${onBackground}',
                        actorLineColor: '${primaryColor}',

                        taskBorderColor: '${primaryColor}',
                        taskBkgColor: '${primaryColor}',
                        taskTextLightColor: '${onPrimary}',
                        taskTextDarkColor: '${onBackground}',

                        labelColor: '${onBackground}',
                        errorBkgColor: '${errorColor}',
                        errorTextColor: '${onErrorColor}'
                    }
              });

              window.exportSvgToPng = function() {
                try {
                    const svgElement = document.querySelector('.mermaid svg');
                    if (!svgElement) {
                        AndroidInterface.exportImage('');
                        return;
                    }

                    const canvas = document.createElement('canvas');
                    const ctx = canvas.getContext('2d');

                    const svgRect = svgElement.getBoundingClientRect();
                    const width = svgRect.width;
                    const height = svgRect.height;
                    if (!(width > 0) || !(height > 0)) {
                        AndroidInterface.exportImage('');
                        return;
                    }

                    const maxDimension = 8192;
                    const maxPixels = 16000000;
                    const preferredScale = (window.devicePixelRatio || 1) * 2;
                    const scaleFactor = Math.min(
                        preferredScale,
                        maxDimension / width,
                        maxDimension / height,
                        Math.sqrt(maxPixels / (width * height))
                    );
                    if (!isFinite(scaleFactor) || scaleFactor <= 0) {
                        AndroidInterface.exportImage('');
                        return;
                    }
                    canvas.width = Math.max(1, Math.floor(width * scaleFactor));
                    canvas.height = Math.max(1, Math.floor(height * scaleFactor));

                    const svgXml = new XMLSerializer().serializeToString(svgElement);
                    const svgBase64 = btoa(unescape(encodeURIComponent(svgXml)));

                    const img = new Image();
                    img.onload = function() {
                        ctx.fillStyle = '${background}';
                        ctx.fillRect(0, 0, canvas.width, canvas.height);
                        ctx.drawImage(img, 0, 0, canvas.width, canvas.height);

                        ctx.font = '14px Arial';
                        ctx.fillStyle = '${onBackground}';
                        ctx.fillText('rikka-ai.com', 20, canvas.height - 10);

                        const pngBase64 = canvas.toDataURL('image/png').split(',')[1];
                        AndroidInterface.exportImage(pngBase64);
                    };
                    img.onerror = function(e) {
                        AndroidInterface.exportImage('');
                    }
                    img.src = 'data:image/svg+xml;base64,' + svgBase64;
                } catch (e) {
                    AndroidInterface.exportImage('');
                }
              };
            </script>
            <script>
            (function() {
              var bridge = window.AndroidPreviewBridge;
              if (!bridge) return;
              var lastHeight = 0;
              var lastWidth = 0;
              var pending = false;
              function measure() {
                pending = false;
                var svg = document.querySelector('.mermaid svg');
                if (!svg) return;
                var height = Math.ceil(document.body.getBoundingClientRect().height);
                var width = Math.round(window.innerWidth);
                if (height > 0 && (Math.abs(height - lastHeight) >= 2 || width !== lastWidth)) {
                  lastHeight = height;
                  lastWidth = width;
                  bridge.onContentHeight(height, width);
                }
              }
              function schedule() {
                if (pending) return;
                pending = true;
                window.requestAnimationFrame(measure);
              }
              window.addEventListener('load', function() { window.setTimeout(schedule, 0); });
              window.addEventListener('resize', schedule);
              if (typeof ResizeObserver !== 'undefined') {
                new ResizeObserver(schedule).observe(document.body);
              }
              if (document.fonts && document.fonts.ready) document.fonts.ready.then(schedule);
              schedule();
            })();
            </script>
        </body>
        </html>
    """.trimIndent()
}

import * as React from "react";
import { useTranslation } from "react-i18next";

import { X } from "lucide-react";

import Markdown from "~/components/markdown/lazy-markdown";
import { Button } from "~/components/ui/button";
import { cn } from "~/lib/utils";

import { getCodePreviewLanguage } from "./code-preview-language";
import type { WorkbenchPanel } from "./workbench-context";

interface WorkbenchHostProps {
  panel: WorkbenchPanel;
  onClose: () => void;
  className?: string;
}

interface WorkbenchPanelRenderer {
  render: (panel: WorkbenchPanel) => React.ReactNode;
}

function readStringField(payload: Record<string, unknown>, key: string): string {
  const value = payload[key];
  return typeof value === "string" ? value : "";
}

// 预览页由同一服务器提供（web-ui/public/code-preview.html），服务端只对该路径放行内联脚本
const CODE_PREVIEW_URL = "/code-preview.html";
const CODE_PREVIEW_READY = "rikkahub:code-preview-ready";
const CODE_PREVIEW_RENDER = "rikkahub:code-preview-render";
const MERMAID_BUNDLE_URL = "/mermaid.min.js";

let mermaidBundlePromise: Promise<string> | null = null;

/** 按需读取打包进 APK 的 Mermaid 单文件脚本，失败时允许下次重试 */
function loadMermaidBundle(): Promise<string> {
  if (!mermaidBundlePromise) {
    mermaidBundlePromise = fetch(MERMAID_BUNDLE_URL)
      .then((response) => {
        if (!response.ok) throw new Error(`HTTP ${response.status}`);
        return response.text();
      })
      .catch((error) => {
        mermaidBundlePromise = null;
        throw error;
      });
  }
  return mermaidBundlePromise;
}

/**
 * 在独立的沙箱预览页里渲染完整 HTML 文档：srcdoc 会继承 Web UI 的严格 CSP，内联脚本跑不了，
 * 所以改为加载预览页，等它就绪后用 postMessage 把文档传进去
 * 只给 allow-scripts：预览页是不透明来源，碰不到 Web UI 的存储与 API
 * 预览页渲染后会丢掉自己的监听器，文档变化时由调用方换 key 重新挂载
 */
function SandboxedPreviewFrame({
  title,
  html,
  mermaidScript,
}: {
  title: string;
  html: string;
  mermaidScript?: string;
}) {
  const iframeRef = React.useRef<HTMLIFrameElement | null>(null);

  React.useEffect(() => {
    const onMessage = (event: MessageEvent) => {
      const frameWindow = iframeRef.current?.contentWindow;
      // 沙箱 iframe 的来源是不透明的 "null"，只能靠 source 认出是自己的预览页
      if (!frameWindow || event.source !== frameWindow || event.origin !== "null") return;
      const data = event.data as { type?: unknown } | null;
      if (data?.type !== CODE_PREVIEW_READY) return;
      frameWindow.postMessage({ type: CODE_PREVIEW_RENDER, html, mermaidScript }, "*");
    };
    window.addEventListener("message", onMessage);
    return () => window.removeEventListener("message", onMessage);
  }, [html, mermaidScript]);

  return (
    <iframe
      ref={iframeRef}
      title={title}
      sandbox="allow-scripts"
      src={CODE_PREVIEW_URL}
      className="h-full w-full border-0"
    />
  );
}

function CodePreviewPanel({ panel }: { panel: WorkbenchPanel }) {
  const { t } = useTranslation();
  const [mode, setMode] = React.useState<"preview" | "source">("preview");
  const [mermaidBundle, setMermaidBundle] = React.useState<string | null>(null);
  const [mermaidBundleError, setMermaidBundleError] = React.useState<string | null>(null);

  const language = readStringField(panel.payload, "language");
  const normalizedLanguage = getCodePreviewLanguage(language);
  const code = readStringField(panel.payload, "code");

  const canRenderPreview =
    normalizedLanguage === "html" ||
    normalizedLanguage === "svg" ||
    normalizedLanguage === "markdown" ||
    normalizedLanguage === "mermaid";

  React.useEffect(() => {
    setMode(canRenderPreview ? "preview" : "source");
  }, [canRenderPreview, panel.payload]);

  React.useEffect(() => {
    if (normalizedLanguage !== "mermaid") return;
    let cancelled = false;
    setMermaidBundleError(null);
    loadMermaidBundle().then(
      (bundle) => {
        if (!cancelled) setMermaidBundle(bundle);
      },
      (error) => {
        if (!cancelled) {
          setMermaidBundleError(error instanceof Error ? error.message : String(error));
        }
      },
    );
    return () => {
      cancelled = true;
    };
  }, [normalizedLanguage]);

  const iframeDoc = React.useMemo(() => {
    if (normalizedLanguage === "html") {
      return code;
    }

    if (normalizedLanguage === "svg") {
      return `<!doctype html><html><body style="margin:0;display:flex;align-items:center;justify-content:center;padding:16px;">${code}</body></html>`;
    }

    if (normalizedLanguage === "mermaid") {
      const encodedCode = encodeURIComponent(code);
      return `<!doctype html>
<html>
  <head>
    <meta charset="UTF-8" />
    <meta name="viewport" content="width=device-width, initial-scale=1.0" />
    <style>
      html, body {
        margin: 0;
        padding: 0;
        background: #ffffff;
        color: #1f2937;
        font-family: ui-sans-serif, system-ui, sans-serif;
      }
      #container {
        min-height: 100vh;
        box-sizing: border-box;
        padding: 16px;
        display: flex;
        justify-content: center;
      }
      #diagram {
        width: 100%;
      }
      #error {
        display: none;
        width: 100%;
        white-space: pre-wrap;
        color: #b91c1c;
        background: #fef2f2;
        border: 1px solid #fecaca;
        border-radius: 8px;
        padding: 12px;
        font-size: 12px;
      }
    </style>
  </head>
  <body>
    <div id="container">
      <div id="diagram"></div>
      <pre id="error"></pre>
    </div>
    <script type="module">
      const source = decodeURIComponent("${encodedCode}");
      const diagram = document.getElementById("diagram");
      const errorEl = document.getElementById("error");

      async function loadMermaid() {
        const bundled = window.__RIKKAHUB_MERMAID_SOURCE__;
        if (typeof bundled !== "string" || bundled.length === 0) {
          throw new Error("Mermaid 本地资源未加载");
        }
        if (window.mermaid) return window.mermaid;

        const blobUrl = URL.createObjectURL(
          new Blob([bundled], { type: "text/javascript" })
        );
        try {
          await new Promise((resolve, reject) => {
            const script = document.createElement("script");
            script.src = blobUrl;
            script.onload = resolve;
            script.onerror = () => reject(new Error("Mermaid 本地资源加载失败"));
            document.head.appendChild(script);
          });
        } finally {
          URL.revokeObjectURL(blobUrl);
        }
        if (!window.mermaid) {
          throw new Error("Mermaid 本地资源未初始化");
        }
        return window.mermaid;
      }

      try {
        const mermaid = await loadMermaid();
        mermaid.initialize({
          startOnLoad: false,
          suppressErrorRendering: true,
          // MOD r25 (F-RWEB-21)：loose 会放行图内 HTML 里的脚本/事件属性，改 strict
          securityLevel: "strict",
        });
        const id = "mermaid-" + Math.random().toString(36).slice(2);
        const result = await mermaid.render(id, source.trim());
        if (diagram) {
          diagram.innerHTML = result.svg;
        }
      } catch (error) {
        if (errorEl) {
          errorEl.style.display = "block";
          errorEl.textContent = error instanceof Error ? error.message : String(error);
        }
      }
    </script>
  </body>
</html>`;
    }

    return "";
  }, [code, normalizedLanguage]);

  return (
    <div className="flex h-full min-h-0 flex-col">
      <div className="flex items-center gap-2 border-b px-3 py-2">
        <Button
          type="button"
          size="sm"
          variant={mode === "preview" ? "secondary" : "ghost"}
          disabled={!canRenderPreview}
          onClick={() => {
            setMode("preview");
          }}
        >
          {t("workbench.preview")}
        </Button>
        <Button
          type="button"
          size="sm"
          variant={mode === "source" ? "secondary" : "ghost"}
          onClick={() => {
            setMode("source");
          }}
        >
          {t("workbench.source_code")}
        </Button>
      </div>

      <div className="flex-1 min-h-0">
        {mode === "preview" && canRenderPreview ? (
          normalizedLanguage === "markdown" ? (
            <div className="h-full overflow-auto p-4">
              <Markdown content={code} allowCodePreview={false} />
            </div>
          ) : normalizedLanguage === "mermaid" && !mermaidBundle ? (
            <div className="flex h-full items-center justify-center p-4 text-center text-muted-foreground text-xs">
              {mermaidBundleError
                ? `${t("workbench.mermaid_load_failed")} (${mermaidBundleError})`
                : t("workbench.mermaid_loading")}
            </div>
          ) : (
            <SandboxedPreviewFrame
              key={iframeDoc}
              title={panel.title}
              html={iframeDoc}
              mermaidScript={normalizedLanguage === "mermaid" ? (mermaidBundle ?? undefined) : undefined}
            />
          )
        ) : (
          <pre className="h-full overflow-auto bg-muted/30 p-4 text-xs">
            {code || t("workbench.empty_content")}
          </pre>
        )}
      </div>
    </div>
  );
}

function UnknownPanel({ panel }: { panel: WorkbenchPanel }) {
  return (
    <div className="h-full overflow-auto p-4">
      <div className="rounded-lg border bg-muted/30 p-3 text-xs">
        <pre>{JSON.stringify(panel.payload, null, 2)}</pre>
      </div>
    </div>
  );
}

const PANEL_RENDERERS: Record<string, WorkbenchPanelRenderer> = {
  "code-preview": {
    render: (panel) => <CodePreviewPanel panel={panel} />,
  },
};

export function WorkbenchHost({ panel, onClose, className }: WorkbenchHostProps) {
  const { t } = useTranslation();
  const renderer = PANEL_RENDERERS[panel.type];

  return (
    <section className={cn("flex h-full min-h-0 flex-col border-l", className)}>
      <div className="flex items-center justify-between gap-2 border-b px-3 py-2">
        <div className="min-w-0">
          <div className="truncate font-medium text-sm">{panel.title}</div>
          <div className="truncate text-muted-foreground text-xs">
            {t("workbench.type_label", { type: panel.type })}
          </div>
        </div>
        <Button
          aria-label={t("workbench.close_panel")}
          type="button"
          size="icon-sm"
          variant="ghost"
          onClick={onClose}
        >
          <X className="size-4" />
        </Button>
      </div>

      <div className="flex-1 min-h-0">
        {renderer ? renderer.render(panel) : <UnknownPanel panel={panel} />}
      </div>
    </section>
  );
}

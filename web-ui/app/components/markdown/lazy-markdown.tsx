import * as React from "react";

import { cn } from "~/lib/utils";
import type { MarkdownProps } from "./markdown";

const Markdown = React.lazy(() => import("./markdown"));

export default function LazyMarkdown(props: MarkdownProps) {
  return (
    <React.Suspense
      fallback={
        <div className={cn("markdown whitespace-pre-wrap break-words", props.className)}>
          {props.content}
        </div>
      }
    >
      <Markdown {...props} />
    </React.Suspense>
  );
}

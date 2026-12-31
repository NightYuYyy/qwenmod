import * as React from "react";

import i18n from "~/i18n";

export function meta() {
  return [
    { title: i18n.t("page:conversations.meta.title") },
    {
      name: "description",
      content: i18n.t("page:conversations.meta.description"),
    },
  ];
}

const LazyConversationsPage = React.lazy(() => import("~/routes/conversations"));

function RouteLoadingFallback() {
  return (
    <div className="flex h-screen w-screen items-center justify-center bg-background">
      <div className="flex items-center gap-1.5">
        {[0, 1, 2].map((index) => (
          <div
            key={index}
            className="h-2.5 w-2.5 animate-bounce rounded-full bg-primary"
            style={{ animationDelay: `${index * 0.15}s` }}
          />
        ))}
      </div>
    </div>
  );
}

export default function ConversationsRoute() {
  return (
    <React.Suspense fallback={<RouteLoadingFallback />}>
      <LazyConversationsPage />
    </React.Suspense>
  );
}

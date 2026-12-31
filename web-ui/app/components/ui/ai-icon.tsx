import * as React from "react";

import { cn } from "~/lib/utils";
import { fetchWebAuthBlob } from "~/services/api";

export interface AIIconProps {
  name: string;
  size?: number;
  loading?: boolean;
  className?: string;
  imageClassName?: string;
}

function toFallbackText(name: string): string {
  const trimmed = name.trim();
  if (trimmed.length === 0) {
    return "A";
  }

  return trimmed.slice(0, 1).toUpperCase();
}

// Icons are protected by Web auth; fetch with the Authorization header and reuse blob URLs.
const iconUrlCache = new Map<string, Promise<string>>();

function loadIconUrl(name: string): Promise<string> {
  const cached = iconUrlCache.get(name);
  if (cached) return cached;

  const pending = fetchWebAuthBlob(`ai-icon?name=${encodeURIComponent(name)}`)
    .then((blob) => URL.createObjectURL(blob))
    .catch((error) => {
      iconUrlCache.delete(name);
      throw error;
    });
  iconUrlCache.set(name, pending);
  return pending;
}

export function AIIcon({
  name,
  size = 24,
  loading = false,
  className,
  imageClassName,
}: AIIconProps) {
  const normalizedName = name.trim() || "auto";
  const fallbackText = toFallbackText(normalizedName);
  const [src, setSrc] = React.useState<string | null>(null);
  const [loadFailed, setLoadFailed] = React.useState(false);

  React.useEffect(() => {
    let active = true;
    setSrc(null);
    setLoadFailed(false);

    loadIconUrl(normalizedName)
      .then((url) => {
        if (active) setSrc(url);
      })
      .catch(() => {
        if (active) setLoadFailed(true);
      });

    return () => {
      active = false;
    };
  }, [normalizedName]);

  return (
    <span
      className={cn(
        "inline-flex shrink-0 items-center justify-center overflow-hidden rounded-full bg-secondary",
        loading && "animate-pulse",
        className,
      )}
      style={{ width: size, height: size }}
      aria-label={normalizedName}
      title={normalizedName}
    >
      {loadFailed ? (
        <span className="text-[10px] font-medium text-muted-foreground">{fallbackText}</span>
      ) : src ? (
        <img
          src={src}
          alt={normalizedName}
          className={cn("h-[72%] w-[72%] object-contain", imageClassName)}
          loading="lazy"
          decoding="async"
          onError={() => {
            setLoadFailed(true);
          }}
        />
      ) : (
        <span className="h-[72%] w-[72%] animate-pulse rounded-full bg-muted" />
      )}
    </span>
  );
}

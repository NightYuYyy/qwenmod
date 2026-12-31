import * as React from "react";
import { useTranslation } from "react-i18next";
import { LoaderCircle } from "lucide-react";

import { extractErrorMessage } from "~/lib/error";
import {
  ApiError,
  clearWebAuthToken,
  getWebAuthStatus,
  onWebAuthRequired,
  requestWebAuthToken,
} from "~/services/api";
import { Button } from "~/components/ui/button";
import { Card, CardContent, CardDescription, CardHeader, CardTitle } from "~/components/ui/card";
import { Input } from "~/components/ui/input";

type AuthPhase = "checking" | "locked" | "ready";

const PASSWORD_INPUT_ID = "web-auth-password";
const TITLE_ID = "web-auth-title";
const DESCRIPTION_ID = "web-auth-description";
const ERROR_ID = "web-auth-error";

function getFocusableElements(container: HTMLElement): HTMLElement[] {
  return Array.from(
    container.querySelectorAll<HTMLElement>(
      'input, button, a[href], select, textarea, [tabindex]:not([tabindex="-1"])',
    ),
  ).filter((element) => {
    if (element.hasAttribute("disabled")) return false;
    if (element.getAttribute("aria-hidden") === "true") return false;
    return element.tabIndex !== -1;
  });
}

export function WebAuthGate({ children }: { children: React.ReactNode }) {
  const { t } = useTranslation();
  const [phase, setPhase] = React.useState<AuthPhase>("checking");
  const [password, setPassword] = React.useState("");
  const [submitting, setSubmitting] = React.useState(false);
  const [error, setError] = React.useState<string | null>(null);
  const inputRef = React.useRef<HTMLInputElement | null>(null);
  const dialogRef = React.useRef<HTMLDivElement | null>(null);

  React.useEffect(() => {
    let cancelled = false;

    void getWebAuthStatus()
      .then((status) => {
        if (cancelled) return;
        if (!status.required) {
          setPhase("ready");
          return;
        }
        if (status.authenticated) {
          setPhase("ready");
          return;
        }
        clearWebAuthToken();
        setPhase("locked");
      })
      .catch(() => {
        if (cancelled) return;
        // 状态接口不可用时退回旧行为：先挂载应用，确实遇到 401 再弹登录门。
        setPhase("ready");
      });

    return () => {
      cancelled = true;
    };
  }, []);

  React.useEffect(() => {
    // Several requests can hit 401 while the prompt is open; only lock the gate, never reset
    // what the user is typing or the last login error.
    return onWebAuthRequired(() => {
      setPhase("locked");
    });
  }, []);

  React.useEffect(() => {
    if (phase !== "locked") return;
    inputRef.current?.focus();
  }, [phase]);

  const handleDialogKeyDown = React.useCallback((event: React.KeyboardEvent<HTMLDivElement>) => {
    if (event.key !== "Tab") return;
    const container = dialogRef.current;
    if (!container) return;

    const focusable = getFocusableElements(container);
    if (focusable.length === 0) {
      event.preventDefault();
      return;
    }

    const first = focusable[0];
    const last = focusable[focusable.length - 1];
    const active = document.activeElement;

    if (event.shiftKey) {
      if (active === first || !container.contains(active)) {
        event.preventDefault();
        last.focus();
      }
      return;
    }

    if (active === last || !container.contains(active)) {
      event.preventDefault();
      first.focus();
    }
  }, []);

  const resolveErrorMessage = React.useCallback(
    (submitError: unknown) => {
      const code = submitError instanceof ApiError ? submitError.code : null;
      const rawMessage = submitError instanceof Error ? submitError.message : "";
      if (code === 401) {
        return t("web_auth_gate.invalid_password");
      }
      if (code === 429) {
        return t("web_auth_gate.too_many_attempts");
      }
      if (code === 400 && rawMessage.toLowerCase().includes("password is not configured")) {
        return t("web_auth_gate.password_not_configured");
      }
      return extractErrorMessage(submitError, t("web_auth_gate.unlock_failed"));
    },
    [t],
  );

  const onSubmit = React.useCallback(
    async (event: React.FormEvent<HTMLFormElement>) => {
      event.preventDefault();
      if (password.length === 0) {
        setError(t("web_auth_gate.password_required"));
        return;
      }

      setSubmitting(true);
      setError(null);
      try {
        await requestWebAuthToken(password);
        setPhase("ready");
        window.location.reload();
      } catch (submitError) {
        setError(resolveErrorMessage(submitError));
      } finally {
        setSubmitting(false);
      }
    },
    [password, resolveErrorMessage, t],
  );

  if (phase === "checking") {
    return (
      <div
        className="flex h-screen w-screen items-center justify-center bg-background"
        role="status"
        aria-live="polite"
      >
        <LoaderCircle className="size-5 animate-spin text-muted-foreground" />
      </div>
    );
  }

  if (phase === "ready") {
    return <>{children}</>;
  }

  return (
    <div className="fixed inset-0 z-50 flex min-h-dvh items-center justify-center overflow-y-auto bg-background p-4">
      <Card
        ref={dialogRef}
        role="dialog"
        aria-modal="true"
        aria-labelledby={TITLE_ID}
        aria-describedby={DESCRIPTION_ID}
        className="w-full max-w-sm"
        onKeyDown={handleDialogKeyDown}
      >
        <CardHeader>
          <CardTitle id={TITLE_ID}>{t("web_auth_gate.title")}</CardTitle>
          <CardDescription id={DESCRIPTION_ID}>{t("web_auth_gate.description")}</CardDescription>
        </CardHeader>
        <CardContent>
          <form className="space-y-3" onSubmit={onSubmit}>
            <label htmlFor={PASSWORD_INPUT_ID} className="sr-only">
              {t("web_auth_gate.password_placeholder")}
            </label>
            <Input
              ref={inputRef}
              id={PASSWORD_INPUT_ID}
              type="password"
              value={password}
              onChange={(event) => setPassword(event.target.value)}
              placeholder={t("web_auth_gate.password_placeholder")}
              autoComplete="current-password"
              disabled={submitting}
              aria-invalid={error ? true : undefined}
              aria-describedby={error ? ERROR_ID : undefined}
            />
            {error ? (
              <p id={ERROR_ID} role="alert" className="text-sm text-destructive">
                {error}
              </p>
            ) : null}
            <Button className="w-full" type="submit" disabled={submitting}>
              {submitting ? t("web_auth_gate.unlocking") : t("web_auth_gate.unlock")}
            </Button>
          </form>
        </CardContent>
      </Card>
    </div>
  );
}

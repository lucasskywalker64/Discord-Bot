import { lazy, Suspense, useCallback, useEffect, useState } from "react";
import { createRoot } from "react-dom/client";
import { DashboardShell, Field, Panel } from "./dashboard";
import { GeneralSettingsPanel } from "./general";
import { GuildPanel } from "./guilds";
import { TwitchPanel } from "./twitch";
import { TwitchCheckInPanel } from "./twitchCheckIn";
import { TwitchShoutoutsPanel } from "./twitchShoutouts";
import "./dashboard.css";

const MessagesPanel = lazy(async () => ({ default: (await import("./messages")).MessagesPanel }));
const ReactionRolesPanel = lazy(async () => ({ default: (await import("./reactionRoles")).ReactionRolesPanel }));
const TicketsSettingsPanel = lazy(async () => ({ default: (await import("./tickets")).TicketsSettingsPanel }));
const TwitchNotificationsPanel = lazy(async () => ({ default: (await import("./twitchNotifications")).TwitchNotificationsPanel }));
const YouTubeNotificationsPanel = lazy(async () => ({ default: (await import("./youtubeNotifications")).YouTubeNotificationsPanel }));

type Session = { authenticated: boolean; discordAvailable: boolean; recent: boolean; csrfToken: string };
type Account = { id: string; discordId: string; discordUsername: string; hasRecoveryCode: boolean };
type Identity = { id: string; username: string };
type Replacement = { confirmation: string; current: Identity; proposed: Identity };

const outcomes = new Map([
  ["expired", "This Discord authorization attempt expired or was already used. Start again."],
  ["rejected", "Discord authorization did not complete. Try again."],
  ["unavailable", "Discord sign-in is unavailable. Contact the installation administrator."],
  ["reauthenticate", "Verify your current Discord login before replacing it."],
  ["conflict", "That Discord identity is already linked to a dashboard account."],
  ["recovery_invalid", "That recovery code or link is invalid or has expired."],
  ["recovery_signed_in", "Sign out before starting recovery, then reopen the link or enter your recovery code."],
]);

async function dashboardGet<T>(endpoint: string): Promise<T> {
  const response = await fetch(`/dashboard/api/${endpoint}`);
  if (!response.ok) throw new Error("The dashboard could not be loaded.");
  return response.json();
}

function PublicDashboard() {
  const [session, setSession] = useState<Session>();
  const [account, setAccount] = useState<Account>();
  const [replacement, setReplacement] = useState<Replacement>();
  const [recoveryCode, setRecoveryCode] = useState("");
  const [linkCode] = useState(() => new URLSearchParams(location.hash.slice(1)).get("recovery"));
  const [showRecovery, setShowRecovery] = useState(() =>
    linkCode !== null || new URLSearchParams(location.search).get("oauth") === "recovery_invalid");
  const [saving, setSaving] = useState(false);
  const [sectionBusy, setSectionBusy] = useState(false);
  const [twitchNotificationsBusy, setTwitchNotificationsBusy] = useState(false);
  const [twitchPanelBusy, setTwitchPanelBusy] = useState(false);
  const [twitchCheckInBusy, setTwitchCheckInBusy] = useState(false);
  const [twitchRevision, setTwitchRevision] = useState(0);
  const [twitchShoutoutsBusy, setTwitchShoutoutsBusy] = useState(false);
  const [error, setError] = useState("");
  const [active, setActive] = useState<"guild" | "general" | "messages" | "reaction-roles" | "tickets" | "twitch" | "youtube" | "account">(() => {
    const params = new URLSearchParams(location.search);
    if (params.get("section") === "twitch" || params.has("twitch")) return "twitch";
    if (params.get("section") === "tickets") return "tickets";
    if (params.get("section") === "messages") return "messages";
    if (params.get("section") === "reaction-roles") return "reaction-roles";
    if (params.get("section") === "youtube") return "youtube";
    return "guild";
  });
  const [result] = useState(() => new URLSearchParams(location.search).get("oauth"));
  const [twitchOutcome, setTwitchOutcome] = useState(() => new URLSearchParams(location.search).get("twitch"));
  const clearTwitchOutcome = useCallback(() => setTwitchOutcome(null), []);
  const isRecovery = result === "recovery_confirm";
  const outcome = outcomes.get(result ?? "");

  async function load() {
    const next = await dashboardGet<Session>("session");
    setAccount(next.authenticated ? await dashboardGet<Account>("account") : undefined);
    setSession(next);
    if (result === "confirm" || isRecovery) {
      if (result === "confirm" && !next.authenticated) {
        setError("Sign in to start a new replacement.");
        return;
      }
      const response = await fetch(isRecovery ? "/dashboard/api/recovery" : "/dashboard/api/replacement");
      if (response.ok) setReplacement(await response.json());
      else setError(outcomes.get("expired")!);
    }
  }

  useEffect(() => {
    if (linkCode !== null) history.replaceState(null, "", location.pathname + location.search);
    void load().catch(() => setError("The dashboard could not be loaded."));
  }, []);

  async function logout() {
    const response = await fetch("/dashboard/api/logout", {
      method: "POST",
      headers: { "X-CSRF-TOKEN": session!.csrfToken },
    });
    if (!response.ok && response.status !== 401) throw new Error("Sign out failed.");
    location.replace("/dashboard/");
  }

  async function confirm() {
    setSaving(true);
    try {
      const response = await fetch(isRecovery ? "/dashboard/api/confirm-recovery" : "/dashboard/api/confirm-replacement", {
        method: "POST",
        headers: { "X-CSRF-TOKEN": session!.csrfToken },
        body: new URLSearchParams({ confirmation: replacement!.confirmation }),
      });
      switch (response.status) {
        case 204: location.replace(isRecovery ? "/dashboard/?oauth=recovered" : "/dashboard/"); break;
        case 409: location.replace("/dashboard/?oauth=conflict"); break;
        case 410: location.replace("/dashboard/?oauth=expired"); break;
        case 401:
        case 428: location.replace("/dashboard/?oauth=reauthenticate"); break;
        default: setError("The replacement could not be confirmed. Try again.");
      }
    } catch {
      setError("The replacement could not be confirmed. Try again.");
    } finally {
      setSaving(false);
    }
  }

  async function generateRecoveryCode() {
    setSaving(true);
    setError("");
    try {
      const response = await fetch("/dashboard/api/recovery-code", {
        method: "POST",
        headers: { "X-CSRF-TOKEN": session!.csrfToken },
      });
      if (response.status === 401 || response.status === 428) {
        location.replace("/dashboard/?oauth=reauthenticate");
        return;
      }
      if (!response.ok) throw new Error();
      const { code } = await response.json() as { code: string };
      setRecoveryCode(code);
      setAccount(current => current && { ...current, hasRecoveryCode: true });
    } catch {
      setError("The recovery code could not be generated. Try again.");
    } finally {
      setSaving(false);
    }
  }

  const heading = !account ? "Discord dashboard"
    : replacement ? "Your account"
    : active === "general" ? "General settings"
    : active === "messages" ? "Messages"
    : active === "reaction-roles" ? "Reaction roles"
    : active === "tickets" ? "Tickets"
    : active === "twitch" ? "Twitch"
    : active === "youtube" ? "YouTube"
    : active === "account" ? "Your account"
    : "Managed guild";

  const navBusy = sectionBusy || twitchNotificationsBusy || twitchPanelBusy || twitchCheckInBusy || twitchShoutoutsBusy;

  return <DashboardShell context="Public dashboard"
    navigation={account && !replacement ? <>
      <button aria-current={active === "guild" ? "page" : undefined} disabled={navBusy}
        onClick={() => setActive("guild")}>Guild</button>
      <button aria-current={active === "general" ? "page" : undefined} disabled={navBusy}
        onClick={() => setActive("general")}>General</button>
      <button aria-current={active === "messages" ? "page" : undefined} disabled={navBusy}
        onClick={() => setActive("messages")}>Messages</button>
      <button aria-current={active === "reaction-roles" ? "page" : undefined} disabled={navBusy}
        onClick={() => setActive("reaction-roles")}>Reaction roles</button>
      <button aria-current={active === "tickets" ? "page" : undefined} disabled={navBusy}
        onClick={() => setActive("tickets")}>Tickets</button>
      <button aria-current={active === "twitch" ? "page" : undefined} disabled={navBusy}
        onClick={() => setActive("twitch")}>Twitch</button>
      <button aria-current={active === "youtube" ? "page" : undefined} disabled={navBusy}
        onClick={() => setActive("youtube")}>YouTube</button>
      <button aria-current={active === "account" ? "page" : undefined} disabled={navBusy}
        onClick={() => setActive("account")}>Account</button>
    </> : null}
    account={account && <>
      <span className="account-name">{account.discordUsername}</span>
      <button onClick={() => void logout().catch(() => setError("Sign out failed. Try again."))}>Sign out</button>
    </>}>
    <header className="heading"><h1>{heading}</h1></header>
    {(error || outcome) && <p className="form-error" role="alert">{error || outcome}</p>}
    {result === "recovered" && <p className="muted" role="status">Discord login recovered. Sign in with the new identity.</p>}
    {account && linkCode !== null &&
      <p className="form-error" role="alert">Sign out and reopen the recovery link to continue.</p>}
    {session ? replacement ? <Panel title={isRecovery ? "Recover Discord login" : "Replace Discord login"}>
        <p>Current login <strong>{replacement.current.username}</strong> ({replacement.current.id})</p>
        <p>Proposed login <strong>{replacement.proposed.username}</strong> ({replacement.proposed.id})</p>
        <p className="muted">{!isRecovery && replacement.current.id === replacement.proposed.id
          ? "This is already your current Discord login. Confirming keeps your existing dashboard sessions signed in."
          : "Confirming signs out your old dashboard sessions."}</p>
        <div className="form-actions">
          <button className="primary" disabled={saving} onClick={() => void confirm()}>Confirm Discord login</button>
          <form method="post" action={isRecovery ? "/dashboard/api/discard-recovery" : "/dashboard/api/discard-replacement"}>
            <input type="hidden" name="_csrf" value={session.csrfToken} />
            <input type="hidden" name="confirmation" value={replacement.confirmation} />
            <button type="submit" disabled={saving}>Cancel</button>
          </form>
        </div>
    </Panel> : account ? active === "guild" ? (
      <GuildPanel csrf={session.csrfToken} recent={session.recent} />
    ) : active === "general" ? (
      <GeneralSettingsPanel csrf={session.csrfToken} onManageGuild={() => setActive("guild")}
        onBusyChange={setSectionBusy} />
    ) : active === "messages" ? (
      <Suspense fallback={<p role="status">Loading message settings…</p>}>
        <MessagesPanel csrf={session.csrfToken} onManageGuild={() => setActive("guild")}
          onBusyChange={setSectionBusy} />
      </Suspense>
    ) : active === "reaction-roles" ? (
      <Suspense fallback={<p role="status">Loading reaction-role mappings…</p>}>
        <ReactionRolesPanel csrf={session.csrfToken} onManageGuild={() => setActive("guild")}
          onBusyChange={setSectionBusy} />
      </Suspense>
    ) : active === "tickets" ? (
      <Suspense fallback={<p role="status">Loading ticket settings…</p>}>
        <TicketsSettingsPanel csrf={session.csrfToken} onManageGuild={() => setActive("guild")}
          onBusyChange={setSectionBusy} />
      </Suspense>
    ) : active === "twitch" ? <>
      <Suspense fallback={<p role="status">Loading followed Twitch channels…</p>}>
        <TwitchNotificationsPanel csrf={session.csrfToken} onManageGuild={() => setActive("guild")}
          onBusyChange={setTwitchNotificationsBusy} />
      </Suspense>
      <TwitchPanel csrf={session.csrfToken} initialOutcome={twitchOutcome}
        onClearOutcome={clearTwitchOutcome} onBusyChange={setTwitchPanelBusy}
        onStateChange={() => setTwitchRevision(v => v + 1)} />
      <TwitchCheckInPanel csrf={session.csrfToken} onManageGuild={() => setActive("guild")}
        onBusyChange={setTwitchCheckInBusy} externalRevision={twitchRevision} />
      <TwitchShoutoutsPanel csrf={session.csrfToken} revision={twitchRevision}
        onBusyChange={setTwitchShoutoutsBusy} />
    </> : active === "youtube" ? (
      <Suspense fallback={<p role="status">Loading followed YouTube channels…</p>}>
        <YouTubeNotificationsPanel csrf={session.csrfToken} onManageGuild={() => setActive("guild")}
          onBusyChange={setSectionBusy} />
      </Suspense>
    ) : <>
      <Panel title="Discord login">
        <p className="muted">{account.discordUsername} ({account.discordId})</p>
        {session.discordAvailable && (session.recent
          ? <DiscordAction action="replace-discord" csrf={session.csrfToken} label="Replace Discord login" />
          : <DiscordAction action="reauthenticate" csrf={session.csrfToken} label="Verify current Discord login" />)}
      </Panel>
      <Panel title="Recovery code" description="Save a recovery code somewhere safe so you can recover your dashboard account if you lose access to Discord.">
        {recoveryCode ? <>
          <Field name="new-recovery-code" label="Save this code now" value={recoveryCode} readOnly autoComplete="off" />
          <button type="button" onClick={() => setRecoveryCode("")}>Done</button>
        </> : session.recent
          ? <button type="button" disabled={saving} onClick={() => void generateRecoveryCode()}>
            {account.hasRecoveryCode ? "Replace recovery code" : "Generate recovery code"}
          </button>
          : <p className="muted">Verify your current Discord login to generate a recovery code.</p>}
        {!recoveryCode && account.hasRecoveryCode && session.recent &&
          <p className="muted">Generating a new code invalidates the previous one.</p>}
      </Panel>
    </> : <Panel title={showRecovery ? "Recover Discord login" : "Sign in"}>
      {session.discordAvailable
        ? showRecovery ? <>
          <form method="post" action="/dashboard/api/recover">
            <input type="hidden" name="_csrf" value={session.csrfToken} />
            {linkCode === null
              ? <Field name="credential" label="Recovery code" autoComplete="off" required maxLength={64} />
              : <input type="hidden" name="credential" value={linkCode} />}
            <p className="muted">Continue with the Discord identity you want to use for this account.</p>
            <div className="form-actions">
              <button className="primary" type="submit">Continue with Discord</button>
              <a href="/dashboard/">Back to sign-in</a>
            </div>
          </form>
        </> : <>
          <DiscordAction action="sign-in" csrf={session.csrfToken} label="Sign in with Discord" />
          <div className="form-actions">
            <button type="button" onClick={() => setShowRecovery(true)}>Use a recovery code</button>
          </div>
        </>
        : <p>Discord sign-in is currently unavailable.</p>}
    </Panel> : !error && <p role="status">Loading…</p>}
  </DashboardShell>;
}

function DiscordAction({ action, csrf, label }: { action: string; csrf: string; label: string }) {
  return <form method="post" action={`/dashboard/api/${action}`}>
    <input type="hidden" name="_csrf" value={csrf} />
    <button className="primary" type="submit">{label}</button>
  </form>;
}

createRoot(document.getElementById("root")!).render(<PublicDashboard />);

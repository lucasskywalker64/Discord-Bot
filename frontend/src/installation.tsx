import { useEffect, useState } from "react";
import { Field, Panel, Toggle } from "./dashboard";
import type { FieldErrors } from "./dashboard";
import { adminRequest } from "./api";
import type { Configuration, Status } from "./api";

// This placeholder is masked by the input. PostgreSQL cannot store a NUL in a secret.
const MASK_CHARACTER = "\0";
const SAVED_SECRET_MASK = MASK_CHARACTER.repeat(8);
const STATUS_POLL_INTERVAL_MS = 3000;

function selectSavedSecret({ currentTarget }: { currentTarget: HTMLInputElement }) {
  if (currentTarget.value === SAVED_SECRET_MASK) currentTarget.select();
}

function SecretField({ name, label, configured, required, error }: {
  name: string;
  label: string;
  configured: boolean;
  required: boolean;
  error?: string;
}) {
  return <>
    {configured && <input type="hidden" name={`${name}.configured`} value="true" />}
    <Field name={name} label={label} type="password" autoComplete="off" required={required} error={error}
      data-provider-secret defaultValue={configured ? SAVED_SECRET_MASK : ""}
      aria-description={configured ? "A value is saved. Type to replace it or delete it to clear it on save." : undefined}
      onFocus={selectSavedSecret} onClick={selectSavedSecret}
      onChange={({ currentTarget }) => {
        if (currentTarget.value.includes(MASK_CHARACTER)) {
          currentTarget.value = currentTarget.value.replaceAll(MASK_CHARACTER, "");
        }
      }} />
  </>;
}

export function DiscordFields({ value, errors, setup }: {
  value: Configuration["discord"]; errors: FieldErrors; setup?: boolean;
}) {
  const [botEnabled, setBotEnabled] = useState(value.botEnabled);
  const [oauthEnabled, setOauthEnabled] = useState(value.oauthEnabled);
  return <>
    {!setup && <Toggle name="discord.botEnabled" label="Enable the Discord bot"
      checked={botEnabled} onChange={setBotEnabled} />}
    <SecretField name="discord.botToken" label="Bot token" configured={value.botTokenConfigured}
      required={setup || botEnabled} error={errors["discord.botToken"]} />
    <Toggle name="discord.oauthEnabled" label="Enable public Discord sign-in"
      checked={oauthEnabled} onChange={setOauthEnabled} />
    <div className="field-grid">
      <Field name="discord.clientId" label="Application ID" defaultValue={value.clientId ?? ""}
        required={oauthEnabled} error={errors["discord.clientId"]} />
      <SecretField name="discord.clientSecret" label="Client secret" configured={value.clientSecretConfigured}
        required={oauthEnabled} error={errors["discord.clientSecret"]} />
    </div>
    <CallbackField name="discord.callbackUrl" label="Dashboard OAuth callback URL" value={value.callbackUrl}
      template="<public-origin>/dashboard/oauth/discord/callback"
      error={errors["discord.callbackUrl"]} />
    <CallbackField name="discord.transcriptCallbackUrl" label="Transcript OAuth callback URL"
      value={value.transcriptCallbackUrl}
      template="<public-origin>/transcripts/oauth/discord/callback"
      hint="Register both Discord redirect URLs under OAuth2 -> Redirects so public dashboard sign-in and ticket transcript viewing work independently." />
  </>;
}

export function TwitchFields({ value, errors }: { value: Configuration["twitch"]; errors: FieldErrors }) {
  const [enabled, setEnabled] = useState(value.enabled);
  return <>
    <Toggle name="twitch.enabled" label="Enable Twitch" checked={enabled} onChange={setEnabled} />
    <div className="field-grid">
      <Field name="twitch.clientId" label="Client ID" defaultValue={value.clientId ?? ""}
        required={enabled} error={errors["twitch.clientId"]} />
      <SecretField name="twitch.clientSecret" label="Client secret" configured={value.clientSecretConfigured}
        required={enabled} error={errors["twitch.clientSecret"]} />
    </div>
    <CallbackField name="twitch.callbackUrl" value={value.callbackUrl}
      template="<public-origin>/dashboard/oauth/twitch/callback"
      hint="The /dashboard/oauth/twitch/callback path is required. The full URL must exactly match the redirect URL registered in Twitch."
      error={errors["twitch.callbackUrl"]} />
    <CallbackField name="twitch.webhookUrl" label="EventSub webhook URL" value={value.webhookUrl}
      template="<public-origin>/api/webhooks/twitch"
      hint="Twitch EventSub webhooks deliver to this public URL using an automatically managed signing secret. Ensure your reverse proxy forwards POST requests here." />
  </>;
}

export function YouTubeFields({ value, errors }: { value: Configuration["youtube"]; errors: FieldErrors }) {
  return <>
    <SecretField name="youtube.apiKey" label="YouTube Data API key" configured={value.apiKeyConfigured}
      required={false} error={errors["youtube.apiKey"]} />
    <CallbackField name="youtube.webhookUrl" label="WebSub callback base URL" value={value.webhookUrl}
      template="<public-origin>/api/webhooks/youtube"
      hint="Your public reverse proxy must forward GET and POST requests under this path." />
  </>;
}

function CallbackField({ name, label = "OAuth callback URL", value, template, hint, error }: {
  name: string;
  label?: string;
  value: string | null;
  template?: string;
  hint?: string;
  error?: string;
}) {
  return <>
    <Field name={name} label={label} value={value ?? template ?? ""} readOnly
      placeholder="Set the public base URL in Server settings" error={error}
      onFocus={({ currentTarget }) => currentTarget.select()} />
    {hint && <p className="muted">{hint}</p>}
  </>;
}

export function ServerFields({ value, errors }: { value: Configuration; errors: FieldErrors }) {
  return <Field name="publicUrl" label="Public base URL" type="url" placeholder="https://bot.example.com"
    defaultValue={value.publicUrl ?? ""} required={value.discord.oauthEnabled || value.twitch.enabled || value.youtube.apiKeyConfigured}
    error={errors.publicUrl} />;
}

export function StorageFields({ value, errors }: { value: Configuration["storage"]; errors: FieldErrors }) {
  const [enabled, setEnabled] = useState(value.enabled);
  return <>
    <Toggle name="storage.enabled" label="Enable attachment storage" checked={enabled} onChange={setEnabled} />
    <Field name="storage.endpoint" label="S3 endpoint URL" type="url" defaultValue={value.endpoint ?? ""}
      required={enabled} error={errors["storage.endpoint"]} />
    <div className="field-grid">
      <Field name="storage.bucket" label="Bucket" defaultValue={value.bucket ?? ""}
        required={enabled} error={errors["storage.bucket"]} />
      <Field name="storage.region" label="Region" defaultValue={value.region ?? ""} placeholder="auto" />
      <SecretField name="storage.accessKey" label="Access key" configured={value.accessKeyConfigured}
        required={enabled} error={errors["storage.accessKey"]} />
      <SecretField name="storage.secretKey" label="Secret key" configured={value.secretKeyConfigured}
        required={enabled} error={errors["storage.secretKey"]} />
    </div>
  </>;
}

const labels: Record<Status["state"], string> = {
  DISABLED: "Disabled", CONFIGURED: "Configured", CONNECTING: "Connecting",
  CONNECTED: "Connected", UNAVAILABLE: "Unavailable",
};

const verificationTime = new Intl.DateTimeFormat(undefined, { dateStyle: "medium", timeStyle: "short" });

export function IntegrationStatus({ configuration, busy, retry }: {
  configuration: Configuration;
  busy: boolean;
  retry: () => void;
}) {
  const [poll, setPoll] = useState<{ source: Configuration; latest?: Configuration; failed: boolean }>();
  const [expanded, setExpanded] = useState(false);

  useEffect(() => {
    let stopped = false;
    let timer = window.setTimeout(refresh, STATUS_POLL_INTERVAL_MS);

    async function refresh() {
      try {
        const latest = await adminRequest<Configuration>("configuration");
        if (!stopped) setPoll({ source: configuration, latest, failed: false });
      } catch {
        if (!stopped) setPoll(previous => ({
          source: configuration,
          latest: previous?.source === configuration ? previous.latest : undefined,
          failed: true,
        }));
      } finally {
        if (!stopped) timer = window.setTimeout(refresh, STATUS_POLL_INTERVAL_MS);
      }
    }

    return () => {
      stopped = true;
      window.clearTimeout(timer);
    };
  }, [configuration]);

  const currentPoll = poll?.source === configuration ? poll : undefined;
  const overview = currentPoll?.latest ?? configuration;
  const integrations: { title: string; status: Status; verification?: { at: string; message: string } }[] = [
    { title: "Discord bot", status: overview.discord.status },
    { title: "Discord OAuth", status: {
      state: overview.discord.oauthEnabled ? "CONFIGURED" : "DISABLED",
      message: "Application credentials saved.",
      lastFailure: null,
    }, verification: overview.discord.oauthVerifiedAt
      ? { at: overview.discord.oauthVerifiedAt, message: "Authorization test passed on" } : undefined },
    { title: "Twitch", status: overview.twitch.status, verification: overview.twitch.oauthVerifiedAt
      ? { at: overview.twitch.oauthVerifiedAt, message: "Authorization test passed on" } : undefined },
    { title: "YouTube", status: overview.youtube.status, verification: overview.youtube.verifiedAt
      ? { at: overview.youtube.verifiedAt, message: "API key check passed on" } : undefined },
    { title: "Attachment storage", status: overview.storage.status, verification: overview.storage.verifiedAt
      ? { at: overview.storage.verifiedAt, message: "Upload, download, and cleanup passed on" } : undefined },
  ];
  return <Panel title="Integration status">
    <button className="secondary status-details-toggle" type="button" aria-expanded={expanded}
      aria-controls="integration-details" onClick={() => setExpanded(!expanded)}>
      {expanded ? "Hide details" : "Show details"}
    </button>
    <dl className="integrations" id="integration-details" data-expanded={expanded}>
      {integrations.map(({ title, status, verification }) => <div key={title}>
        <dt>{title}<span className={`status ${verification ? "verified" : status.state.toLowerCase()}`}>
          {verification ? "Verified" : labels[status.state]}
        </span></dt>
        {status.state !== "DISABLED" && <dd>{verification ? <>
          {verification.message} <time dateTime={verification.at}>{verificationTime.format(new Date(verification.at))}</time>.
        </> : status.message}</dd>}
        {title === "Discord bot" && status.state === "UNAVAILABLE" &&
          <dd><button className="secondary" type="button" onClick={retry} disabled={busy}>Retry connection</button></dd>}
      </div>)}
    </dl>
    {currentPoll?.failed && <p role="status" className="muted">Could not update status. Retrying…</p>}
  </Panel>;
}

function value(form: FormData, name: string) {
  return String(form.get(name) ?? "");
}

function secret(form: FormData, name: string) {
  const input = value(form, name);
  if (input === SAVED_SECRET_MASK) return { action: "KEEP" };
  const entered = input.replaceAll(MASK_CHARACTER, "");
  if (entered) return { action: "REPLACE", value: entered };
  return { action: form.has(`${name}.configured`) ? "CLEAR" : "KEEP" };
}

export function discordUpdate(form: FormData, setup = false) {
  return {
    botEnabled: setup || form.has("discord.botEnabled"), botToken: secret(form, "discord.botToken"),
    oauthEnabled: form.has("discord.oauthEnabled"), clientId: value(form, "discord.clientId"),
    clientSecret: secret(form, "discord.clientSecret"),
  };
}

export function twitchUpdate(form: FormData) {
  return {
    enabled: form.has("twitch.enabled"), clientId: value(form, "twitch.clientId"),
    clientSecret: secret(form, "twitch.clientSecret"),
  };
}

export function youTubeUpdate(form: FormData) {
  return secret(form, "youtube.apiKey");
}

export function serverUpdate(form: FormData) {
  return { publicUrl: value(form, "publicUrl") };
}

export function storageUpdate(form: FormData) {
  return {
    enabled: form.has("storage.enabled"), endpoint: value(form, "storage.endpoint"),
    bucket: value(form, "storage.bucket"), region: value(form, "storage.region"),
    accessKey: secret(form, "storage.accessKey"), secretKey: secret(form, "storage.secretKey"),
  };
}

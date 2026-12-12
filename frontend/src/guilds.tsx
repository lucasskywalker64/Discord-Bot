import { useEffect, useState } from "react";
import { Panel } from "./dashboard";

type Claim = { id: string; enrollment: string; state: string; needsProof: boolean; problem: string | null };
type Guilds = {
  owned: { id: string; name: string; occupied: boolean; reserved: boolean }[];
  current: Claim | null;
  destination: Claim | null;
  preparation: { id: string; attempt: string; invite: string } | null;
  requests: { id: string; guild: string; status: string; reason: string | null }[];
  invite: string | null;
  ready: boolean;
  notice: string | null;
};

const root = "/dashboard/api/guilds";
const statuses: Record<string, string> = {
  PENDING: "Awaiting administrator review",
  APPROVED: "Approved. Verify ownership to complete release.",
  RELEASING: "Approved. Waiting for the bot to leave.",
  REJECTED: "Release declined",
  RESOLVED: "Release complete",
};

export function GuildPanel({ csrf, recent }: { csrf: string; recent: boolean }) {
  const [data, setData] = useState<Guilds>();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [detach, setDetach] = useState("");
  const [verify, setVerify] = useState(false);
  const [revision, setRevision] = useState(0);

  useEffect(() => {
    let active = true;
    let timer: number;
    async function refresh() {
      try {
        const response = await fetch(root);
        if (!active) return;
        if (response.status === 401) return location.reload();
        if (!response.ok) throw new Error();
        const view = await response.json() as Guilds;
        if (active) {
          setData(view);
          const waiting = view.destination || view.current?.state === "LEAVING"
            || view.requests.some(r => r.status === "RELEASING");
          timer = window.setTimeout(refresh, waiting ? 1500 : 15000);
        }
      } catch {
        if (active) setError("Guild information could not be loaded. Reload the page to try again.");
      }
    }
    void refresh();
    return () => { active = false; clearTimeout(timer); };
  }, [revision]);

  async function act(action: string) {
    setBusy(true);
    setError("");
    try {
      const response = await fetch(root + "/" + action, { method: "POST", headers: { "X-CSRF-TOKEN": csrf } });
      if (response.status === 401) return location.reload();
      if (response.status === 428) setVerify(true);
      else if (response.status === 403) setError("Check that you still own this guild and refresh the list.");
      else if (response.status === 409) setError("Check the bot has joined and review the current enrollment below.");
      else if (!response.ok) throw new Error();
      else setDetach("");
    } catch {
      setError("Could not verify the change. Check the current status before trying again.");
    } finally {
      setBusy(false);
      setRevision(value => value + 1);
    }
  }

  function authorize(action: string, label: string) {
    return <form method="post" action={"/dashboard/api/" + action}>
      <input type="hidden" name="_csrf" value={csrf} />
      <button className="secondary">{label}</button>
    </form>;
  }

  function button(action: string, label: string, primary = false) {
    return <button className={primary ? "primary" : "secondary"} disabled={busy}
      onClick={() => void act(action)}>{label}</button>;
  }

  const checkLogin = (!recent || verify) && authorize("reauthenticate", "Verify Discord login");
  if (!data) return <Panel title="Managed guild"><p role="status">{error || "Loading guilds…"}</p></Panel>;
  const { current, preparation, destination, owned, requests } = data;
  const leaving = current?.state === "LEAVING";
  const name = (id: string) => owned.find(g => g.id === id)?.name ?? "Guild";
  const title = (id: string) => name(id) + " (" + id + ")";
  const target = destination ?? preparation;
  const changing = current && !leaving;
  const reviewingDetach = current && current.enrollment === detach;
  const loss = changing && <p className="muted">Confirming makes the bot leave {title(current.id)} and clears its
    settings permanently. Ticket history and transcript access stay intact.</p>;

  return <Panel title="Managed guild" description="Choose one Discord server you own. You can change it later.">
    {error && <p className="form-error" role="alert">{error}</p>}
    {data.notice === "OWNERSHIP_LOST" && <p role="status">Ownership changed. Choose a different guild.</p>}
    {data.notice === "EXPIRED" && <p role="status">The reservation expired after 24 hours without progress.</p>}
    {current && <div className="guild-block">
      <strong>{title(current.id)}</strong>
      {leaving ? <p role="status">Leaving this guild. Cleanup will retry automatically.</p>
        : reviewingDetach ? <>
          {loss}
          <div className="form-actions">
            {checkLogin || button("detach?id=" + current.id + "&enrollment=" + current.enrollment, "Confirm detachment", true)}
            <button className="secondary" onClick={() => setDetach("")}>Cancel</button>
          </div>
        </> : <>
          {current.state === "SUSPENDED" ? <>
            <p>Bot removed. Your settings are saved.</p>
            <div className="form-actions">
              {data.invite && <a href={data.invite} target="_blank" rel="noreferrer">Invite bot again</a>}
              {checkLogin || button("retry?reconnect=true&enrollment=" + current.enrollment, "Reconnect")}
            </div>
          </> : data.ready ? <p className="saved">Commands ready</p> : <>
            <p role="status">Enrolled. Commands are unavailable or still registering.</p>
            {button("retry?enrollment=" + current.enrollment, "Retry registration")}
          </>}
          {!target && <button className="secondary" onClick={() => setDetach(current.enrollment)}>Detach</button>}
        </>}
    </div>}
    {destination && <div className="guild-block">
      <strong>Reserved for you · {title(destination.id)}</strong>
      <p role="status">{destination.needsProof ? "Your login changed. Confirm ownership again."
        : destination.problem === "INVITE_REQUIRED" ? "Invite the bot again to finish switching."
        : destination.problem ? "Discord is unavailable. Verification will retry automatically."
        : leaving ? "Waiting for departure before switching." : "Verifying ownership and bot membership."}</p>
      <p className="muted">The reservation expires after 24 hours without progress. Abandoning it cannot restore your previous guild.</p>
      <div className="form-actions">
        {data.invite && (destination.needsProof || destination.problem === "INVITE_REQUIRED") &&
          <a href={data.invite} target="_blank" rel="noreferrer">Invite bot again</a>}
        {(destination.needsProof || destination.problem === "INVITE_REQUIRED") &&
          (checkLogin || button("reconfirm?enrollment=" + destination.enrollment, "Confirm ownership", true))}
        {button("abandon?enrollment=" + destination.enrollment, "Abandon destination")}
      </div>
    </div>}
    {preparation && <div className="guild-block">
      <strong>{title(preparation.id)}</strong>
      <p className="muted">Invite the bot if needed, then return here to confirm. Your selection is saved.</p>
      <a href={preparation.invite} target="_blank" rel="noreferrer">Invite bot to {name(preparation.id)}</a>
      {loss}
      <div className="form-actions">
        {!leaving && (checkLogin || button("confirm?attempt=" + preparation.attempt,
          changing ? "Confirm replacement" : "Confirm enrollment", true))}
        {button("cancel?attempt=" + preparation.attempt, "Cancel")}
      </div>
    </div>}
    {!target && !reviewingDetach && <>
      {!owned.length && <p>No owned guilds found.</p>}
      {owned.filter(g => g.id !== current?.id).map(g =>
        <div key={g.id} className="guild-row">
          <div><strong>{g.name}</strong><small>{g.id}</small></div>
          {g.reserved ? "Reserved" : g.occupied
            ? requests.some(r => r.guild === g.id && !["REJECTED","RESOLVED"].includes(r.status))
              ? "Under review" : authorize("guilds/request-release?id=" + g.id, "Request release")
            : button("prepare?id=" + g.id, (changing ? "Replace with " : "Choose ") + g.name)}
        </div>)}
    </>}
    <div className="form-actions">{authorize("guilds/refresh", "Refresh guilds")}</div>
    {requests.map(r => <div key={r.id} className="guild-block">
      <strong>{title(r.guild)}</strong>
      <p>{statuses[r.status]}</p>
      {r.reason && <p className="muted">{r.reason}</p>}
      {r.status === "APPROVED" && authorize("guilds/prove-release?id=" + r.id, "Verify ownership")}
    </div>)}
  </Panel>;
}

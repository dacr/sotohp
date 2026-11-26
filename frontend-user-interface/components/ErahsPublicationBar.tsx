"use client";

// Publishing a portfolio as an erahs album. Once published, the backend keeps the album in step with
// the portfolio by itself (photos added, removed, re-cropped, re-described): this bar only starts it,
// shows where it is and how the last sync went, and can force a resync or take the album down.
import { usePortfolioErahs, usePortfolioErahsAction } from "../hooks/usePortfolios";
import { showError } from "../lib/toast";

export function ErahsPublicationBar({ portfolioId, assetCount }: { portfolioId: string; assetCount: number }) {
  const { data: erahs } = usePortfolioErahs(portfolioId);
  const action = usePortfolioErahsAction();

  // Without an erahs token configured on the API side there is nothing to offer.
  if (!erahs?.configured) return null;

  async function run(kind: "publish" | "sync" | "remove", failure: string) {
    try {
      await action.mutateAsync({ portfolioId, action: kind });
    } catch {
      showError(`${failure} (see the API logs)`);
    }
  }

  if (!erahs.publicationId) {
    return (
      <div className="erahs-bar">
        <button
          disabled={assetCount === 0 || action.isPending}
          title="Publish this portfolio as a public erahs album, kept in step with it from then on"
          onClick={() => {
            if (confirm(`Publish this portfolio (${assetCount} photo${assetCount === 1 ? "" : "s"}) as a public erahs album? From then on, its changes are published automatically.`))
              run("publish", "Failed to publish on erahs");
          }}
        >
          ⇪ Publish on erahs
        </button>
      </div>
    );
  }

  const status = erahs.syncing
    ? "syncing…"
    : erahs.lastSyncAt
      ? `${erahs.itemCount} photo${erahs.itemCount === 1 ? "" : "s"}${erahs.published ? "" : " · not public (empty)"} · synced ${new Date(erahs.lastSyncAt).toLocaleString()}`
      : "waiting for the first sync…";

  return (
    <div className="erahs-bar">
      {erahs.url && (
        <a href={erahs.url} target="_blank" rel="noopener noreferrer" title="The public album on erahs">
          erahs album ↗
        </a>
      )}
      <span className="muted">{status}</span>
      {erahs.skippedCount > 0 && <span className="muted">· {erahs.skippedCount} video(s) not published</span>}
      {erahs.lastError && !erahs.syncing && (
        <span className="erahs-error" title={erahs.lastError}>
          ⚠ {erahs.lastError}
        </span>
      )}
      <span style={{ flex: 1 }} />
      <button disabled={erahs.syncing || action.isPending} title="Bring the erahs album back in step with the portfolio" onClick={() => run("sync", "Failed to sync on erahs")}>
        ↻ Resync
      </button>
      <button
        disabled={action.isPending}
        title="Delete the erahs album (the portfolio is kept)"
        onClick={() => {
          if (confirm("Delete the erahs album of this portfolio? Its public page goes away; the portfolio is kept.")) run("remove", "Failed to remove the erahs album");
        }}
      >
        Unpublish
      </button>
    </div>
  );
}

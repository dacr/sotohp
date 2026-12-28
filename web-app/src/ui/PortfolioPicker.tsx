// Adds photos to a portfolio, one or a whole selection, a new portfolio made on the way when needed.
import { useQueryClient } from "@tanstack/react-query";
import { useState } from "react";
import type { Media } from "../lib/api-client";
import { matches, usePortfolios } from "../lib/data";
import { runPooled } from "../lib/faces";
import { plural } from "../lib/format";
import { useApi } from "../lib/session";
import { Icon } from "./icons";
import { Field, FilterField, reportFailure, Sheet, Spinner, toast } from "./kit";

export function PortfolioPicker({ medias, onClose, onAdded }: { medias: Media[]; onClose: () => void; onAdded?: () => void }) {
  const api = useApi();
  const qc = useQueryClient();
  const { data: portfolios } = usePortfolios();
  const [filter, setFilter] = useState("");
  const [description, setDescription] = useState("");
  const [busy, setBusy] = useState(false);
  const single = medias.length === 1;

  async function add(portfolioId: string, name: string) {
    const failed = await runPooled(
      medias,
      (media) =>
        api.addPortfolioAsset(portfolioId, {
          originalId: media.original.id,
          description: (single && description.trim()) || undefined,
        }),
      1 // each one rewrites the portfolio
    );
    await Promise.all([qc.invalidateQueries({ queryKey: ["portfolios"] }), qc.invalidateQueries({ queryKey: ["portfolio", portfolioId] })]);
    if (failed.length > 0) toast(`${plural(failed.length, "photo was", "photos were")} not added to ${name}`, { bad: true });
    else {
      toast(single ? `Added to ${name}` : `${plural(medias.length, "photo")} added to ${name}`);
      onAdded?.();
    }
  }

  async function run(change: () => Promise<void>) {
    if (busy) return;
    setBusy(true);
    try {
      await change();
      onClose();
    } catch (error) {
      reportFailure(error, "The portfolio was not created");
      setBusy(false);
    }
  }

  const found = (portfolios ?? []).filter((portfolio) => matches(filter, portfolio.name, portfolio.description));
  const newName = filter.trim();
  return (
    <Sheet title={single ? "Add to a portfolio" : `Add ${plural(medias.length, "photo")} to a portfolio`} onClose={onClose}>
      {single && (
        <Field label="Description in the portfolio">
          <input value={description} placeholder="Optional" onChange={(event) => setDescription(event.target.value)} />
        </Field>
      )}
      <FilterField value={filter} onChange={setFilter} placeholder="Find or name a new portfolio" />
      {!portfolios ? (
        <Spinner label="Loading the portfolios" />
      ) : (
        <ul className="menu">
          {newName && !portfolios.some((portfolio) => portfolio.name === newName) && (
            <li>
              <button type="button" disabled={busy} onClick={() => run(async () => add((await api.createPortfolio({ name: newName })).id, newName))}>
                <Icon name="add" />
                <span>Create “{newName}”</span>
              </button>
            </li>
          )}
          {found.map((portfolio) => {
            const held = medias.filter((media) => portfolio.assets?.some((asset) => asset.originalId === media.original.id)).length;
            return (
              <li key={portfolio.id}>
                <button type="button" disabled={busy} onClick={() => run(() => add(portfolio.id, portfolio.name))}>
                  <Icon name="portfolios" />
                  <span>{portfolio.name}</span>
                  <small>{held > 0 ? (single ? "Already there" : `${held} already there`) : plural(portfolio.assetCount, "photo")}</small>
                </button>
              </li>
            );
          })}
          {found.length === 0 && !newName && <li className="muted">Name your first portfolio above.</li>}
        </ul>
      )}
    </Sheet>
  );
}

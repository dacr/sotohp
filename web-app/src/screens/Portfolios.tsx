import { useQuery, useQueryClient } from "@tanstack/react-query";
import { useEffect, useMemo, useRef, useState } from "react";
import type { Asset, Portfolio as PortfolioData } from "../lib/api-client";
import { compareText, matches, useMedia, useOriginalKey, usePortfolio, usePortfolioChanges, usePortfolios } from "../lib/data";
import { count, dateTime, plural } from "../lib/format";
import { usePref, useScreenState } from "../lib/prefs";
import { Link, navigate, useBackToClose } from "../lib/router";
import { useApi } from "../lib/session";
import { CropField } from "../ui/CropField";
import { useKeys, useNarrow } from "../ui/hooks";
import { Icon } from "../ui/icons";
import { attempt, confirmChoice, Empty, Field, FilterField, IconButton, LoadError, MenuSheet, Sheet, Spinner, toast } from "../ui/kit";
import { AssetImage } from "../ui/OriginalImage";
import { TopBar } from "../ui/Shell";
import { VirtualGrid } from "../ui/VirtualGrid";
import { openPhoto } from "../viewer/source";
import { Stage, type Slide, type StageHandle } from "../viewer/Stage";

export function Portfolios() {
  const { data: portfolios, error, refetch } = usePortfolios();
  const [filter, setFilter] = useScreenState("portfolios.filter", "");
  const [creating, setCreating] = useState(false);
  const narrow = useNarrow();
  const found = (portfolios ?? []).filter((portfolio) => matches(filter, portfolio.name, portfolio.description));
  return (
    <>
      <TopBar title="Portfolios" subtitle={portfolios && plural(portfolios.length, "portfolio")} actions={<IconButton icon="add" label="Create a portfolio" onClick={() => setCreating(true)} />}>
        {(portfolios?.length ?? 0) > 6 && (
          <div className="top-bar-tools">
            <FilterField value={filter} onChange={setFilter} placeholder="Filter by name" />
          </div>
        )}
      </TopBar>
      {!portfolios && !error && <Spinner label="Loading the portfolios" />}
      {!portfolios && error && <LoadError what="the portfolios" error={error} retry={() => void refetch()} />}
      {portfolios && found.length === 0 && (
        <Empty icon="portfolios" title={filter ? "No portfolio matches" : "No portfolio yet"}>
          <p>{filter ? "Try fewer letters." : "Gather your best photos: create a portfolio, then add photos to it from the viewer or a selection."}</p>
          {!filter && (
            <button type="button" className="button primary" onClick={() => setCreating(true)}>
              Create a portfolio
            </button>
          )}
        </Empty>
      )}
      <VirtualGrid count={found.length} minWidth={narrow ? 160 : 210} minColumns={2} gap={narrow ? 12 : 20} height={(width) => width + 58}>
        {(index, box) => {
          const portfolio = found[index];
          const covers = (portfolio.assets ?? []).slice(0, 4);
          return (
            <Link key={portfolio.id} to={`/portfolios/${portfolio.id}`} className="card" style={box} title={portfolio.description}>
              <span className={`card-cover mosaic mosaic-${covers.length}`}>{covers.length > 0 ? covers.map((asset, i) => <AssetImage key={i} asset={asset} />) : <Icon name="portfolios" size={40} />}</span>
              <span className="card-text">
                <strong>{portfolio.name}</strong>
                <small>{plural(portfolio.assetCount, "photo")}</small>
              </span>
            </Link>
          );
        }}
      </VirtualGrid>
      {creating && <PortfolioEditor onClose={() => setCreating(false)} />}
    </>
  );
}

function PortfolioEditor({ portfolio, onClose }: { portfolio?: PortfolioData; onClose: () => void }) {
  const api = useApi();
  const qc = useQueryClient();
  const [name, setName] = useState(portfolio?.name ?? "");
  const [description, setDescription] = useState(portfolio?.description ?? "");
  const [busy, setBusy] = useState(false);

  async function submit() {
    if (!name.trim() || busy) return;
    setBusy(true);
    const body = { name: name.trim(), description: description.trim() || undefined };
    let created: PortfolioData | undefined;
    const saved = await attempt(
      async () => {
        if (portfolio) await api.updatePortfolio(portfolio.id, body);
        else created = await api.createPortfolio(body);
      },
      "The portfolio was not saved",
      portfolio ? "Portfolio saved" : "Portfolio created"
    );
    setBusy(false);
    if (!saved) return;
    void qc.invalidateQueries({ queryKey: ["portfolios"] });
    if (portfolio) void qc.invalidateQueries({ queryKey: ["portfolio", portfolio.id] });
    onClose();
    if (created) navigate(`/portfolios/${created.id}`);
  }

  return (
    <Sheet
      title={portfolio ? "Edit portfolio" : "Create a portfolio"}
      size="small"
      onClose={onClose}
      onSubmit={submit}
      footer={
        <>
          <button type="button" className="button" onClick={onClose}>
            Cancel
          </button>
          <button type="submit" className="button primary" disabled={!name.trim() || busy}>
            {portfolio ? "Save" : "Create"}
          </button>
        </>
      }
    >
      <Field label="Name">
        <input data-autofocus value={name} onChange={(event) => setName(event.target.value)} />
      </Field>
      <Field label="Description">
        <textarea rows={3} value={description} onChange={(event) => setDescription(event.target.value)} />
      </Field>
    </Sheet>
  );
}

type Sort = "timestamp" | "description" | "added";
const time = (iso?: string) => (iso ? Date.parse(iso) : Number.NEGATIVE_INFINITY);
const compareTime = (a?: string, b?: string) => (time(a) === time(b) ? 0 : time(b) - time(a));
const orders: Record<Sort, (a: Asset, b: Asset) => number> = {
  timestamp: (a, b) => compareTime(a.timestamp, b.timestamp),
  // the undescribed ones last
  description: (a, b) => Number(!a.description?.trim()) - Number(!b.description?.trim()) || compareText(a.description?.trim() ?? "", b.description?.trim() ?? "") || compareTime(a.timestamp, b.timestamp),
  added: (a, b) => compareTime(a.addedAt, b.addedAt) || compareTime(a.timestamp, b.timestamp),
};

export function Portfolio({ portfolioId }: { portfolioId: string }) {
  const api = useApi();
  const qc = useQueryClient();
  const narrow = useNarrow();
  const { data: portfolio, error, refetch } = usePortfolio(portfolioId);
  const { remove } = usePortfolioChanges(portfolioId);
  const [sort, setSort] = usePref<Sort>("app.portfolio.sort", "timestamp");
  const [viewed, setViewed] = useState<number | null>(null);
  const [edited, setEdited] = useState<Asset | null>(null);
  const [menu, setMenu] = useState<"menu" | "edit" | Asset | null>(null);
  const assets = useMemo(() => [...(portfolio?.assets ?? [])].sort(orders[sort] ?? orders.timestamp), [portfolio, sort]);

  async function openWhole(asset: Asset) {
    const accessKey = await api
      .getState(asset.originalId)
      .then((state) => state.mediaAccessKey)
      .catch(() => undefined);
    if (!accessKey) return toast("This photo is no longer in the collection", { bad: true });
    const items = assets.map(({ originalId }) => ({ originalId, accessKey: originalId === asset.originalId ? accessKey : undefined }));
    openPhoto({ kind: "list", id: `portfolio:${portfolioId}`, items, index: Math.max(0, assets.indexOf(asset)) }, accessKey);
  }
  async function removeAsset(asset: Asset) {
    if (!(await confirmChoice({ title: "Remove this photo from the portfolio?", text: "The photo itself stays in your collection.", action: "Remove", danger: true }))) return;
    await attempt(() => remove(asset), "The photo was not removed", "Removed from the portfolio");
  }
  async function deletePortfolio() {
    if (!portfolio) return;
    if (!(await confirmChoice({ title: `Delete ${portfolio.name}?`, text: "Your photos stay. Its erahs album, if it has one, is deleted too.", action: "Delete portfolio", danger: true }))) return;
    if (!(await attempt(() => api.deletePortfolio(portfolioId), "The portfolio was not deleted", "Portfolio deleted"))) return;
    void qc.invalidateQueries({ queryKey: ["portfolios"] });
    navigate("/portfolios", { replace: true });
  }

  return (
    <>
      <TopBar
        back="/portfolios"
        title={portfolio?.name ?? "Portfolio"}
        subtitle={portfolio && plural(assets.length, "photo")}
        actions={
          <>
            {assets.length > 0 && <IconButton icon="play" label="View full screen" onClick={() => setViewed(0)} />}
            <IconButton icon="more" label="More" onClick={() => setMenu("menu")} />
          </>
        }
      >
        {portfolio?.description && <p className="top-bar-text">{portfolio.description}</p>}
        <div className="top-bar-tools">
          <select className="select" aria-label="Order" value={sort} onChange={(event) => setSort(event.target.value as Sort)}>
            <option value="timestamp">Newest photos first</option>
            <option value="description">By description</option>
            <option value="added">Latest additions first</option>
          </select>
          {portfolio && <ErahsAlbum portfolioId={portfolioId} assetCount={assets.length} />}
        </div>
      </TopBar>
      {!portfolio && !error && <Spinner label="Opening the portfolio" />}
      {!portfolio && error && <LoadError what="this portfolio" error={error} retry={() => void refetch()} />}
      {portfolio && assets.length === 0 && (
        <Empty icon="portfolios" title="No photo yet">
          <p>Select photos in Photos or in the search results, then add them here.</p>
        </Empty>
      )}
      <VirtualGrid id={`portfolio:${portfolioId}`} count={assets.length} minWidth={narrow ? 160 : 200} minColumns={2} gap={narrow ? 6 : 14} height={(width) => width + 40}>
        {(index, box) => {
          const asset = assets[index];
          return (
            <div key={`${asset.originalId}:${JSON.stringify(asset.selectedBox ?? "")}:${asset.addedAt}`} className="card asset" style={box}>
              <button type="button" className="card-cover" aria-label={asset.description || "View this photo"} onClick={() => setViewed(index)}>
                <AssetImage asset={asset} />
                {asset.selectedBox && (
                  <span className="tile-portfolio" title="Cropped">
                    <Icon name="crop" size={16} />
                  </span>
                )}
              </button>
              <button type="button" className={`plain ${asset.description ? "" : "muted"}`} onClick={() => setEdited(asset)}>
                {asset.description || "Add a description"}
              </button>
              <IconButton icon="more" size={20} label="Actions on this photo" className="card-action" onClick={() => setMenu(asset)} />
            </div>
          );
        }}
      </VirtualGrid>

      {menu === "menu" && portfolio && (
        <MenuSheet
          title={portfolio.name}
          onClose={() => setMenu(null)}
          items={[
            { icon: "edit", label: "Edit the name and description", onSelect: () => setMenu("edit") },
            { icon: "refresh", label: "Read it again", onSelect: () => void refetch() },
            { icon: "trash", label: "Delete this portfolio", danger: true, onSelect: () => void deletePortfolio() },
          ]}
        />
      )}
      {menu === "edit" && portfolio && <PortfolioEditor portfolio={portfolio} onClose={() => setMenu(null)} />}
      {menu && typeof menu === "object" && (
        <MenuSheet
          title={menu.description || "Photo"}
          onClose={() => setMenu(null)}
          items={[
            { icon: "crop", label: "Edit the crop and description", onSelect: () => setEdited(menu) },
            { icon: "photos", label: "Open the whole photo", onSelect: () => void openWhole(menu) },
            { icon: "trash", label: "Remove from the portfolio", danger: true, onSelect: () => void removeAsset(menu) },
          ]}
        />
      )}
      {viewed !== null && assets.length > 0 && (
        <AssetViewer assets={assets} index={Math.min(viewed, assets.length - 1)} onIndex={setViewed} onClose={() => setViewed(null)} onEdit={setEdited} onOpenWhole={(asset) => void openWhole(asset)} />
      )}
      {edited && <AssetEditor portfolioId={portfolioId} asset={edited} onClose={() => setEdited(null)} />}
    </>
  );
}

function AssetEditor({ portfolioId, asset, onClose }: { portfolioId: string; asset: Asset; onClose: () => void }) {
  const { change } = usePortfolioChanges(portfolioId);
  const { data: accessKey } = useOriginalKey(asset.originalId);
  const { data: media } = useMedia(accessKey ?? undefined);
  const [description, setDescription] = useState(asset.description ?? "");
  const [box, setBox] = useState(asset.selectedBox ?? null);
  const [busy, setBusy] = useState(false);

  async function submit() {
    if (busy) return;
    setBusy(true);
    const before: Asset = { originalId: asset.originalId, selectedBox: asset.selectedBox, description: asset.description, addedAt: asset.addedAt };
    const after: Asset = { originalId: asset.originalId, selectedBox: box ?? undefined, description: description.trim() || undefined };
    const saved = await attempt(() => change(before, after), "The photo was not changed", "Saved");
    setBusy(false);
    if (saved) onClose();
  }

  return (
    <Sheet
      title="Edit in the portfolio"
      size="large"
      dirty={!busy && (description !== (asset.description ?? "") || box !== (asset.selectedBox ?? null))}
      onClose={onClose}
      onSubmit={submit}
      footer={
        <>
          <button type="button" className="button" onClick={onClose}>
            Cancel
          </button>
          <button type="submit" className="button primary" disabled={busy}>
            Save
          </button>
        </>
      }
    >
      <Field label="Description">
        <input value={description} onChange={(event) => setDescription(event.target.value)} />
      </Field>
      {media ? <CropField media={media} value={box} onChange={setBox} /> : accessKey === null ? <p className="notice">This photo is no longer in the collection.</p> : <Spinner label="Loading the photo" />}
    </Sheet>
  );
}

function useSlide(asset: Asset | undefined, id: number): Slide | undefined {
  const { data: accessKey } = useOriginalKey(asset?.originalId);
  const { data: media } = useMedia(accessKey ?? undefined);
  return asset && accessKey ? { id: String(id), accessKey, media, crop: asset.selectedBox } : undefined;
}

/** The photos of a portfolio as it shows them : cropped, turned, with their description. */
function AssetViewer({ assets, index, onIndex, onClose, onEdit, onOpenWhole }: { assets: Asset[]; index: number; onIndex: (index: number) => void; onClose: () => void; onEdit: (asset: Asset) => void; onOpenWhole: (asset: Asset) => void }) {
  const stage = useRef<StageHandle>(null);
  const [bare, setBare] = useState(false);
  useBackToClose(true, onClose);
  // round and round, as in the classic interface
  const at = (place: number) => (place + assets.length) % assets.length;
  const asset = assets[index];
  const current = useSlide(asset, index);
  const several = assets.length > 1;
  const previous = useSlide(several ? assets[at(index - 1)] : undefined, index - 1);
  const next = useSlide(several ? assets[at(index + 1)] : undefined, index + 1);
  const { data: missing } = useOriginalKey(asset.originalId);
  const move = (step: 1 | -1) => several && onIndex(at(index + step));

  useEffect(() => {
    document.documentElement.classList.add("viewer-open");
    return () => document.documentElement.classList.remove("viewer-open");
  }, []);
  useKeys(true, (event) => {
    const actions: Record<string, () => void> = {
      Escape: () => (stage.current?.isZoomed() ? stage.current.resetZoom() : onClose()),
      ArrowRight: () => move(1),
      ArrowLeft: () => move(-1),
      Home: () => onIndex(0),
      End: () => onIndex(assets.length - 1),
      "+": () => stage.current?.zoomBy(1.4),
      "-": () => stage.current?.zoomBy(1 / 1.4),
      "0": () => stage.current?.resetZoom(),
    };
    const run = actions[event.key];
    if (!run) return;
    event.preventDefault();
    event.stopImmediatePropagation();
    run();
  });

  return (
    <div className={`viewer ${bare ? "bare" : ""}`} role="dialog" aria-modal="true" aria-label="Portfolio photo">
      <div className="viewer-stage">
        {current ? (
          <Stage ref={stage} current={current} previous={previous} next={next} original onMove={move} onTap={() => setBare(!bare)} onDismiss={onClose} onSwipeUp={() => {}} onZoomed={() => {}} />
        ) : (
          missing === null && (
            <div className="viewer-error">
              <p>This photo is no longer in the collection.</p>
            </div>
          )
        )}
      </div>
      <header className="viewer-top">
        <IconButton icon="back" label="Close (Esc)" onClick={onClose} />
        <span className="viewer-title">
          <strong>
            {count(index + 1)} of {count(assets.length)}
          </strong>
        </span>
        <div className="viewer-actions">
          <IconButton icon="crop" label="Edit the crop and description" onClick={() => onEdit(asset)} />
          <IconButton icon="photos" label="Open the whole photo" onClick={() => onOpenWhole(asset)} />
        </div>
      </header>
      {asset.description && <p className="viewer-caption">{asset.description}</p>}
      {several && <IconButton icon="left" size={30} label="Previous photo" className="viewer-side previous" onClick={() => move(-1)} />}
      {several && <IconButton icon="right" size={30} label="Next photo" className="viewer-side next" onClick={() => move(1)} />}
    </div>
  );
}

/** The public album mirroring the portfolio ; nothing when the server has no erahs account. */
function ErahsAlbum({ portfolioId, assetCount }: { portfolioId: string; assetCount: number }) {
  const api = useApi();
  const qc = useQueryClient();
  const [busy, setBusy] = useState(false);
  const { data: erahs } = useQuery({ queryKey: ["erahs", portfolioId], queryFn: () => api.getPortfolioErahs(portfolioId), refetchInterval: (query) => (query.state.data?.syncing ? 3000 : false) });
  if (!erahs?.configured) return null;

  async function run(change: () => Promise<unknown>, failure: string, success: string) {
    setBusy(true);
    await attempt(change, failure, success);
    setBusy(false);
    void qc.invalidateQueries({ queryKey: ["erahs", portfolioId] });
  }

  if (!erahs.publicationId)
    return (
      <button
        type="button"
        className="button"
        disabled={busy || assetCount === 0}
        onClick={async () => {
          if (await confirmChoice({ title: "Publish on erahs?", text: `Anyone with the address will see its ${plural(assetCount, "photo")}. Later changes to the portfolio are published by themselves.`, action: "Publish" }))
            await run(() => api.publishPortfolioErahs(portfolioId), "The portfolio was not published", "Published on erahs");
        }}
      >
        <Icon name="link" size={18} /> Publish on erahs
      </button>
    );

  const state = erahs.syncing ? "Publishing the changes…" : !erahs.lastSyncAt ? "Waiting for its first publication" : `${plural(erahs.itemCount, "photo")} published ${dateTime(erahs.lastSyncAt)}${erahs.published ? "" : ", not public while it is empty"}`;
  return (
    <div className="erahs">
      {erahs.url && (
        <a className="button" href={erahs.url} target="_blank" rel="noopener noreferrer">
          <Icon name="link" size={18} /> Open the erahs album
        </a>
      )}
      <span>
        {state}
        {erahs.skippedCount > 0 && <small>{plural(erahs.skippedCount, "video is", "videos are")} left out</small>}
        {erahs.lastError && !erahs.syncing && <small className="error">{erahs.lastError}</small>}
      </span>
      <button type="button" className="button small" disabled={busy || erahs.syncing} onClick={() => run(() => api.syncPortfolioErahs(portfolioId), "The album was not updated", "The album is being updated")}>
        Update it now
      </button>
      <button
        type="button"
        className="button small"
        disabled={busy}
        onClick={async () => {
          if (await confirmChoice({ title: "Unpublish this portfolio?", text: "Its public album is deleted. The portfolio stays.", action: "Unpublish", danger: true })) await run(() => api.removePortfolioErahs(portfolioId), "The album was not deleted", "Unpublished");
        }}
      >
        Unpublish
      </button>
    </div>
  );
}

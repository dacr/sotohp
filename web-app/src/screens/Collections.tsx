// The sections that do not fit in the bar of a phone, each one opened by a glimpse of what it holds.
import { useMemo } from "react";
import { personName, useBags, usePersons, usePortfolios } from "../lib/data";
import { bagTitle, count } from "../lib/format";
import { Link } from "../lib/router";
import { Icon, type IconName } from "../ui/icons";
import { AssetImage, OriginalImage } from "../ui/OriginalImage";
import { TopBar } from "../ui/Shell";
import { PersonFace } from "../viewer/FaceEditor";
import { bagUrl } from "./Bags";

function Title({ to, icon, label, size }: { to: string; icon: IconName; label: string; size?: number }) {
  return (
    <h2>
      <Link to={to}>
        <Icon name={icon} />
        <span>{label}</span>
        {size !== undefined && <small>{count(size)}</small>}
        <Icon name="right" size={20} />
      </Link>
    </h2>
  );
}

export function Collections() {
  const { data: persons } = usePersons();
  const { data: bags } = useBags();
  const { data: portfolios } = usePortfolios();
  const known = useMemo(() => (persons ?? []).filter((person) => person.chosenFaceId).slice(0, 24), [persons]);
  return (
    <>
      <TopBar title="Collections" />
      <div className="collections">
        <section>
          <Title to="/map" icon="map" label="Map" />
        </section>
        <section>
          <Title to="/persons" icon="persons" label="Persons" size={persons?.length} />
          <ul className="face-strip">
            {known.map((person) => (
              <li key={person.id}>
                <Link to={`/persons/${person.id}`} aria-label={personName(person)}>
                  <PersonFace person={person} size={72} />
                  <span>{person.firstName}</span>
                </Link>
              </li>
            ))}
          </ul>
        </section>
        <section>
          <Title to="/bags" icon="bags" label="Bags" size={bags?.length} />
          <ul className="cover-strip">
            {(bags ?? []).slice(0, 12).map((bag) => (
              <li key={bag.id}>
                <Link to={bagUrl(bag)} title={bag.name}>
                  <OriginalImage originalId={bag.originalId} size={140} icon="bags" />
                  <span>{bagTitle(bag.name)}</span>
                </Link>
              </li>
            ))}
          </ul>
        </section>
        <section>
          <Title to="/portfolios" icon="portfolios" label="Portfolios" size={portfolios?.length} />
          <ul className="cover-strip">
            {(portfolios ?? []).slice(0, 12).map((portfolio) => (
              <li key={portfolio.id}>
                <Link to={`/portfolios/${portfolio.id}`}>
                  <span className="tile-frame">{portfolio.assets?.[0] ? <AssetImage asset={portfolio.assets[0]} /> : <Icon name="portfolios" size={36} />}</span>
                  <span>{portfolio.name}</span>
                </Link>
              </li>
            ))}
          </ul>
        </section>
        <section>
          <Title to="/clusters" icon="clusters" label="Clusters" />
        </section>
      </div>
    </>
  );
}

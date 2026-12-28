import { useEffect, useRef, useState } from "react";
import { personName, useMedia, usePersons, useSearch, useSimilar } from "../lib/data";
import { mediaDate, plural } from "../lib/format";
import { mediaTimestamp } from "../lib/media-timestamp";
import { displayRotationDegrees } from "../lib/orientation";
import { usePref } from "../lib/prefs";
import { Link, navigate, useRoute } from "../lib/router";
import { Icon } from "../ui/icons";
import { Empty, IconButton, LoadError, Spinner } from "../ui/kit";
import { PhotoList } from "../ui/PhotoList";
import { PhotoImage } from "../ui/PhotoTile";
import { TopBar } from "../ui/Shell";
import { PersonFace } from "../viewer/FaceEditor";

const KEPT = 12;

export function Search() {
  const { query } = useRoute();
  const text = query.get("q") ?? "";
  const [typed, setTyped] = useState(text);
  const [recent, setRecent] = usePref<string[]>("app.search.recent", []);
  const input = useRef<HTMLInputElement>(null);
  const { data: medias, error, isFetching, refetch } = useSearch(text);
  const { data: persons } = usePersons();

  useEffect(() => {
    setTyped(text);
  }, [text]);
  // a keyboard on a phone hides half of the screen : it only comes when asked
  useEffect(() => {
    if (!text && window.matchMedia("(hover: hover)").matches) input.current?.focus();
  }, [text]);

  const search = (words: string) => {
    const asked = words.trim();
    if (asked) setRecent([asked, ...recent.filter((other) => other !== asked)].slice(0, KEPT));
    input.current?.blur();
    // going from a search to another one, the back button comes back to the former
    if (asked !== text) navigate(asked ? `/search?q=${encodeURIComponent(asked)}` : "/search");
  };

  const field = (
    <form
      className="search-field"
      role="search"
      onSubmit={(event) => {
        event.preventDefault();
        search(typed);
      }}
    >
      <Icon name="search" />
      <input ref={input} type="search" enterKeyHint="search" autoComplete="off" value={typed} placeholder="Search persons, places, things, dates" aria-label="Search your photos" onChange={(event) => setTyped(event.target.value)} />
      {typed && (
        <IconButton
          icon="close"
          label="Clear"
          onClick={() => {
            setTyped("");
            if (text) navigate("/search");
            input.current?.focus();
          }}
        />
      )}
    </form>
  );

  if (!text || !medias || medias.length === 0)
    return (
      <>
        <TopBar title="Search" className="search-bar">
          {field}
        </TopBar>
        {text && !medias && !error && <Spinner label={`Searching for ${text}`} />}
        {text && !medias && error && <LoadError what="the results" error={error} retry={() => void refetch()} />}
        {text && medias && (
          <Empty icon="search" title={`Nothing found for “${text}”`}>
            <p>Every word has to match. Try fewer words, or a more general one.</p>
          </Empty>
        )}
        {!text && (
          <div className="search-start">
            {recent.length > 0 && (
              <section>
                <header>
                  <h2>Latest searches</h2>
                  <button type="button" className="text-button" onClick={() => setRecent([])}>
                    Forget them
                  </button>
                </header>
                <ul className="chips">
                  {recent.map((words) => (
                    <li key={words}>
                      <button type="button" className="chip" onClick={() => search(words)}>
                        {words}
                      </button>
                    </li>
                  ))}
                </ul>
              </section>
            )}
            {!!persons?.length && (
              <section>
                <header>
                  <h2>Persons</h2>
                </header>
                <ul className="face-strip wrap">
                  {persons
                    .filter((person) => person.chosenFaceId)
                    .map((person) => (
                      <li key={person.id}>
                        <button type="button" onClick={() => search(personName(person))}>
                          <PersonFace person={person} size={72} />
                          <span>{person.firstName}</span>
                        </button>
                      </li>
                    ))}
                </ul>
              </section>
            )}
          </div>
        )}
      </>
    );

  return (
    <PhotoList
      key={text}
      id={`search:${text}`}
      medias={medias}
      header={(sizeButtons) => (
        <TopBar title="Search" documentTitle={text} className="search-bar has-results" subtitle={medias.length >= 1000 ? "The first 1,000 photos" : plural(medias.length, "photo")} actions={sizeButtons}>
          {field}
          {isFetching && <progress className="thin" aria-label="Searching" />}
        </TopBar>
      )}
    />
  );
}

export function Similar({ accessKey }: { accessKey: string }) {
  const { data: reference } = useMedia(accessKey);
  const { data: medias, error, refetch } = useSimilar(accessKey);
  const header = (sizeButtons: React.ReactNode) => (
    <TopBar
      back="/"
      documentTitle="Similar photos"
      title={
        <span className="reference-title">
          <Link to={`/photo/${accessKey}`} className="reference" aria-label="The photo they look like">
            <span className="tile-frame">
              <PhotoImage accessKey={accessKey} size={56} rotation={displayRotationDegrees(reference)} eager />
            </span>
          </Link>
          <span>
            Similar photos
            <small>{reference && (mediaTimestamp(reference) ? `To the one of ${mediaDate(reference)}` : "To this one, which has no date")}</small>
          </span>
        </span>
      }
      actions={sizeButtons}
    />
  );
  if (medias?.length) return <PhotoList id={`similar:${accessKey}`} medias={medias} header={header} />;
  return (
    <>
      {header(null)}
      {!medias && !error && <Spinner label="Comparing with all your photos" />}
      {!medias && error && <LoadError what="the similar photos" error={error} retry={() => void refetch()} />}
      {medias && (
        <Empty icon="similar" title="No similar photo">
          <p>Photos can be compared once a synchronization has analysed them.</p>
        </Empty>
      )}
    </>
  );
}

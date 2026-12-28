import { createRoot } from "react-dom/client";
import "@fontsource-variable/archivo/wdth.css";
import "./styles.css";
import { App } from "./App";

// the page is laid out by the screens themselves, see useScrollMemory
history.scrollRestoration = "manual";
createRoot(document.getElementById("root")!).render(<App />);

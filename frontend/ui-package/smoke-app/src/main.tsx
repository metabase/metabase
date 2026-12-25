import "@metabase/ui/fonts.css";
import { setNonce } from "get-nonce";
import { StrictMode } from "react";
import { createRoot } from "react-dom/client";

import { App } from "./App";

const params = new URLSearchParams(window.location.search);
const stylesheet = params.has("scoped")
  ? import("@metabase/ui/scoped.css")
  : import("@metabase/ui/styles.css");

void stylesheet.then(() => {
  if (params.has("host-dark")) {
    document.documentElement.dataset.mantineColorScheme = "dark";
  }
  const nonce = params.get("nonce");
  if (nonce) {
    setNonce(nonce);
  }

  const root = document.getElementById("root");
  if (root) {
    createRoot(root).render(
      <StrictMode>
        <App />
      </StrictMode>,
    );
  }
});

import { StaticQuestion } from "@metabase/embedding-sdk-react";
import {
  type MetabaseQueryDefinition,
  defineQuery,
  exportToPdf,
  useMetabaseQueryObject,
} from "@metabase/embedding-sdk-react/data-app";
import { useEffect, useRef, useState } from "react";

const ORDERS_TABLE_ID = 5;

const OrdersQuery = defineQuery(
  // This app has no repository to hold a question, so it passes the table
  // query of an app compiled against an older package, which the types no
  // longer admit and the runtime still runs.
  {
    source: { type: "table", id: ORDERS_TABLE_ID },
  } as unknown as MetabaseQueryDefinition,
);

const ALLOWED_URL = "https://allowed.data-app.test/ping";
const BLOCKED_URL = "https://blocked.data-app.test/ping";

// The dev React build re-invokes effects (StrictMode) and the SDK remounts the
// app once while its store initializes, so an unguarded probe fires these
// requests a non-deterministic number of times and the diagnostics counts drift
// between runs. Fire exactly once per page load (the flag resets on reload) so
// the blocked-request assertions are stable.
let hasProbed = false;

function SandboxProbe() {
  useEffect(() => {
    if (hasProbed) {
      return;
    }
    hasProbed = true;
    fetch(ALLOWED_URL).catch(() => {});
    fetch(BLOCKED_URL).catch(() => {});
  }, []);

  return null;
}

export default function App() {
  const { query } = useMetabaseQueryObject(OrdersQuery);
  const reportRef = useRef<HTMLDivElement>(null);
  const [pdfExportError, setPdfExportError] = useState("");

  const handleSaveAsPdf = async () => {
    try {
      if (!reportRef.current) {
        throw new Error("The report isn't rendered");
      }

      await exportToPdf(reportRef.current, { fileName: "dev-app-report.pdf" });
    } catch (error) {
      setPdfExportError(String(error));
    }
  };

  return (
    <div data-testid="dev-app-content" style={{ padding: 24 }}>
      <h1 style={{ margin: "0 0 16px" }}>Vite 6 data app</h1>

      <div ref={reportRef}>
        <h2>Orders report</h2>
        <p>Orders doubled since last year.</p>
      </div>
      <button onClick={handleSaveAsPdf}>Save as PDF</button>
      <div data-testid="dev-app-pdf-export-error">{pdfExportError}</div>

      <div data-testid="dev-app-question" style={{ height: 400 }}>
        {query ? (
          <StaticQuestion card={{ query }} />
        ) : (
          <div data-testid="dev-app-loading">…</div>
        )}
      </div>

      <SandboxProbe />

      <button
        data-testid="dev-app-error-probe"
        onClick={() => console.error("dev-app probe error")}
      >
        Probe error
      </button>
    </div>
  );
}

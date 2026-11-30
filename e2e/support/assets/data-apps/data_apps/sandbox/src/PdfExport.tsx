import { exportToPdf } from "@metabase/embedding-sdk-react/data-app";
import { useRef, useState } from "react";

import { describeError } from "./utils";

// The e2e spec waits for a download with this name.
const PDF_EXPORT_FILE_NAME = "sandbox-report.pdf";

export function PdfExport() {
  const reportRef = useRef<HTMLDivElement>(null);
  const [exportError, setExportError] = useState("");

  const handleSaveAsPdf = async () => {
    try {
      if (!reportRef.current) {
        throw new Error("The report isn't rendered");
      }

      await exportToPdf(reportRef.current, { fileName: PDF_EXPORT_FILE_NAME });
    } catch (err) {
      setExportError(describeError(err));
    }
  };

  return (
    <div style={{ padding: 24 }}>
      <h1 style={{ margin: "0 0 16px" }}>PDF export</h1>
      <button type="button" onClick={handleSaveAsPdf}>
        Save as PDF
      </button>
      <div data-testid="pdf-export-error">{exportError}</div>
      <div ref={reportRef}>
        <section>
          <h2>Revenue</h2>
          <p>Revenue grew in every region this quarter.</p>
        </section>
        <section>
          <h2>Orders</h2>
          <p>Orders doubled since last year.</p>
        </section>
      </div>
    </div>
  );
}

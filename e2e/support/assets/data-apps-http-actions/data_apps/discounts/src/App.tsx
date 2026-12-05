import { useAction } from "@metabase/embedding-sdk-react/data-app";
import { useState } from "react";

import { requestDiscount } from "./metabase.schema";

const DEAL_ID = 42;

export default function App() {
  const { execute, isExecuting, result, error } = useAction(requestDiscount);
  const [discount, setDiscount] = useState("");

  const onRequest = () =>
    // The hook keeps the failure in `error`, which the page shows.
    execute({ deal_id: DEAL_ID, discount_pct: Number(discount) }).catch(
      () => null,
    );

  return (
    <main style={{ fontFamily: "sans-serif", padding: 24 }}>
      <h1>Discounts</h1>
      <label>
        Discount
        <input
          type="number"
          value={discount}
          onChange={(event) => setDiscount(event.target.value)}
        />
      </label>
      <button type="button" disabled={isExecuting} onClick={onRequest}>
        Request discount
      </button>
      {result ? (
        <output aria-label="Discount status">{result.status}</output>
      ) : null}
      {result?.approved_by ? (
        <output aria-label="Approved by">{result.approved_by}</output>
      ) : null}
      {error ? <p role="alert">{error.data.message}</p> : null}
    </main>
  );
}

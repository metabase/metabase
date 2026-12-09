import {
  type ActionExecuteError,
  useAction,
} from "@metabase/embedding-sdk-react/data-app";
import { useState } from "react";

import { requestDiscount } from "./metabase.http-actions";

const DEAL_ID = 42;

export default function App() {
  return (
    <main style={{ fontFamily: "sans-serif", padding: 24 }}>
      <h1>Deal desk</h1>
      <Discount />
    </main>
  );
}

// The hooks keep a failure in `error`, so a section catches what `execute`
// rejects with and shows the failure here.
function Failure({ error }: { error: ActionExecuteError | null }) {
  return error ? <p role="alert">{error.data.message}</p> : null;
}

function Discount() {
  const { execute, isExecuting, result, error } = useAction(requestDiscount);
  const [discount, setDiscount] = useState("");

  const onRequest = () =>
    execute({ deal_id: DEAL_ID, discount_pct: Number(discount) }).catch(
      () => null,
    );

  return (
    <section>
      <h2>Discount</h2>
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
      <Failure error={error} />
    </section>
  );
}

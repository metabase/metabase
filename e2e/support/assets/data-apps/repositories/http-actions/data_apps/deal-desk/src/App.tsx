import {
  type ActionExecuteError,
  useAction,
  useActionInfiniteQuery,
  useActionQuery,
} from "@metabase/embedding-sdk-react/data-app";
import { useState } from "react";

import {
  addDealTags,
  getDeal,
  listDealActivity,
  postDealUpdate,
  requestDiscount,
} from "./metabase.http-actions";

const DEAL_ID = 42;
// The echo endpoint answers any page, so the app ends the activity here.
const LAST_ACTIVITY_PAGE = 3;
const DEAL_UPDATE = "Deal 42 is ready for review";
const DEAL_TAGS = ["renewal", "enterprise"];

export default function App() {
  return (
    <main style={{ fontFamily: "sans-serif", padding: 24 }}>
      <h1>Deal desk</h1>
      <Discount />
      <Deal />
      <Activity />
      <DealUpdate />
      <DealTags />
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

function Deal() {
  const { data, error } = useActionQuery(getDeal, { deal_id: DEAL_ID });

  return (
    <section>
      <h2>Deal</h2>
      {data ? (
        <>
          <output aria-label="Deal name">{data.name}</output>
          <output aria-label="Deal amount">{data.amount}</output>
        </>
      ) : null}
      <Failure error={error} />
    </section>
  );
}

function Activity() {
  const { pages, hasNextPage, fetchNextPage, error } = useActionInfiniteQuery(
    listDealActivity,
    {
      params: { page: 1 },
      getNextParams: (lastPage) => {
        const page = Number(lastPage.page);
        return page < LAST_ACTIVITY_PAGE ? { page: page + 1 } : null;
      },
    },
  );

  return (
    <section>
      <h2>Activity</h2>
      <ul aria-label="Activity">
        {pages.map(({ page }) => (
          <li key={page}>Page {page}</li>
        ))}
      </ul>
      {hasNextPage ? (
        <button type="button" onClick={() => fetchNextPage()}>
          Load more
        </button>
      ) : null}
      <Failure error={error} />
    </section>
  );
}

function DealUpdate() {
  const { execute, isExecuting, result, error } = useAction(postDealUpdate);

  const onPost = () => execute({ text: DEAL_UPDATE }).catch(() => null);

  return (
    <section>
      <h2>Slack</h2>
      <button type="button" disabled={isExecuting} onClick={onPost}>
        Post to Slack
      </button>
      {result ? <output aria-label="Slack post">Posted</output> : null}
      <Failure error={error} />
    </section>
  );
}

function DealTags() {
  const { execute, isExecuting, result, error } = useAction(addDealTags);

  const onTag = () => execute({ tags: DEAL_TAGS }).catch(() => null);

  return (
    <section>
      <h2>Tags</h2>
      <button type="button" disabled={isExecuting} onClick={onTag}>
        Tag deal
      </button>
      {result ? (
        <>
          <output aria-label="Sent query">{result.query}</output>
          <output aria-label="Sent tags">{JSON.stringify(result.tags)}</output>
        </>
      ) : null}
      <Failure error={error} />
    </section>
  );
}

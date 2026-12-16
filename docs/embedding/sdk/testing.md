---
title: Test components that use the modular embedding SDK
summary: Unit test React components that use the modular embedding SDK without connecting to a Metabase. Replace SDK components with your own, and set the signed-in person.
---

# Test components that use the modular embedding SDK

{% include plans-blockquote.html feature="Modular embedding SDK" sdk=true convert_pro_link_to_embedding=true %}

To unit test your React components without connecting to a Metabase, wrap them in `MetabaseTestProvider`. The provider swaps the SDK for a mock, so your tests check your own code: which question you show, what you pass to it, and what happens when someone interacts with it.

`MetabaseTestProvider` is in `@metabase/embedding-sdk-react/testing`, starting with the SDK for Metabase 65.

## Wrap your component in MetabaseTestProvider

Say you have a page that greets the person who's signed in, and shows them a question:

```tsx
import { StaticQuestion, useCurrentUser } from "@metabase/embedding-sdk-react";

export function SalesPage() {
  const user = useCurrentUser();

  return (
    <main>
      <h1>Sales for {user?.first_name}</h1>
      <StaticQuestion questionId={42} />
    </main>
  );
}
```

This test signs in a made-up person, and replaces the question with a paragraph that shows the question's ID. The test uses [Vitest](https://vitest.dev/), [Testing Library](https://testing-library.com/docs/react-testing-library/intro/), and the matchers from [jest-dom](https://github.com/testing-library/jest-dom):

```tsx
import {
  MetabaseTestProvider,
  createMockUser,
} from "@metabase/embedding-sdk-react/testing";
import { render, screen } from "@testing-library/react";
import { expect, it } from "vitest";

import { SalesPage } from "./SalesPage";

it("shows the sales question to the signed-in person", async () => {
  render(
    <MetabaseTestProvider
      user={createMockUser({ first_name: "Ada" })}
      StaticQuestion={({ questionId }) => <p>Question {questionId}</p>}
    >
      <SalesPage />
    </MetabaseTestProvider>,
  );

  expect(await screen.findByText("Sales for Ada")).toBeInTheDocument();
  expect(await screen.findByText("Question 42")).toBeInTheDocument();
});
```

Use `MetabaseTestProvider` in place of `MetabaseProvider`, not around it. If the component that you're testing renders `MetabaseProvider` itself, the test fails with `No mock for useInitData`. Move `MetabaseProvider` up to a parent component, and test the component below it.

Render only one `MetabaseTestProvider` at a time.

## MetabaseTestProvider props

All props are optional.

| Prop                                                                     | What it sets                                                                                                                               | Default                                                                                                             |
| ------------------------------------------------------------------------ | ------------------------------------------------------------------------------------------------------------------------------------------ | ------------------------------------------------------------------------------------------------------------------- |
| An SDK component's name, like `StaticQuestion` or `InteractiveDashboard` | The component to render in place of the SDK component. Your component gets the same props, so it can also call callbacks, like `onCreate`. | Renders nothing, except that `StaticQuestion`, `InteractiveQuestion`, and `DateRangePopover` render their children. |
| `user`                                                                   | The person that `useCurrentUser` returns.                                                                                                  | `null`                                                                                                              |
| `loginStatus`                                                            | The status that `useMetabaseAuthStatus` returns, like `{ status: "loading" }`.                                                             | `{ status: "success" }`                                                                                             |
| `applicationName`                                                        | The name that `useApplicationName` returns.                                                                                                | `"Metabase"`                                                                                                        |
| `availableFonts`                                                         | The fonts that `useAvailableFonts` returns.                                                                                                | `[]`                                                                                                                |
| `dataAppQueries`, `dataAppActions`                                       | Results for the questions and actions in a [data app](../../data-apps/build.md#test-the-app).                                              | `[]`                                                                                                                |

You can replace these components: `CollectionBrowser`, `CreateDashboardModal`, `CreateQuestion`, `DateRangeCalendar`, `DateRangePopover`, `EditableDashboard`, `InteractiveDashboard`, `InteractiveQuestion`, `MetabotQuestion`, `StaticDashboard`, and `StaticQuestion`.

## Create mock data

These functions return an object with made-up values. Pass an object to override the values that your test checks, like `createMockDashboard({ name: "Q3 revenue" })`.

- `createMockUser`
- `createMockDashboard`
- `createMockQuestion`
- `createMockCollection`
- `createMockCollectionItem`

## What these tests don't cover

The mock doesn't load your questions or dashboards, check permissions, or sign anyone in. To check those, test your app against a Metabase.

## Further reading

- [Modular embedding SDK](./introduction.md)
- [Customize loading, error, and empty states](./loading-and-errors.md)
- [Test a data app](../../data-apps/build.md#test-the-app)

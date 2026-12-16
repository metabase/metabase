---
title: Glossary
summary: Define terms to help your team and Metabot understand your data.
---

# Glossary

_Data Studio > Glossary_

The glossary is a place to define terms relevant to your data. Example:

```txt
Credit note: An amount applied after the invoice total to reduce what is due. Excluded from ARR; recognized as a one-time revenue impact in accounting, and avoided where possible.
```
Everyone in your Metabase can read the glossary, but only admins and people in the [Data Analysts](../../people-and-groups/managing.md#data-analysts) group can add, edit, or delete terms.

To see the glossary in Data Reference:

1. If the left navigation sidebar is hidden, open it by clicking on the **three lines** icon in top left.
2. In the left navigation sidebar, click **Databases**.
3. Click "Learn about our data" above the list of databases. This will open [Data Reference](../../exploration-and-organization/data-model-reference.md).
4. In Data Reference, click **Glossary** in the left sidebar.

   ![Glossary in data reference](https://cdn.metabase.com/docs/a212cd7b2ba3abbabeed441476ac3fb67d9f2c7d4d650d2cc43082263e06863d/glossary-in-data-reference.png?w=2382&h=1354)

## Use the glossary to give Metabot context

The glossary is particularly useful for [Metabot](../../ai/metabot.md). When Metabot gets a prompt, it can look up glossary terms to understand your request. For example, if you define "MRR" as "Monthly Recurring Revenue" in your glossary, Metabot will know what you mean when you ask "What's our MRR for Q4?"

![Metabot using the glossary](https://cdn.metabase.com/docs/7c02f4e441825d4ab5ea38c7b492bbb6c7ed952323eec7b257b8a4dfa198d0ff/glossary.png?w=2424&h=1342)

## Manage the glossary

You can manage the glossary in [Data Studio](../data-studio.md). You need to be an admin or in the Data Analysts group to access Data Studio.

1. Click on the **grid** icon in the top right and select **Data Studio**.
2. In the left sidebar, click on **Glossary**.
3. To add a new term, click **+ New term**. Add the term name and its definitions, then click the checkmark to save the term to the glossary.

   To remove a glossary term, hover over it, click the **trash** icon, and confirm.

   To edit a glossary term or definition, click on the term or definition.

Metabot will start using glossary terms automatically.

## Glossary terms sync with the Library

If you [sync the Library to Git](./library.md#versioning-the-library) with [Git integration](./git-integration.md), Metabase syncs your glossary terms along with the rest of the Library.

## Glossary outside Data Studio

In addition to Data Studio, everyone in your Metabase can browse the glossary if they have access to [Data Reference](../../exploration-and-organization/data-model-reference.md). Admins and Data Analysts can also edit the glossary from Data Reference.



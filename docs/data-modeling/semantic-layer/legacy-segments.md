---
title: "Segments"
summary: Create and retire segments, saved filters for the query builder, from the Admin panel's Table Metadata page. Prefer Data Studio for managing segments.
---

# Segments

> Prefer [Data Studio](./segments.md) for managing segments.

To manage segments:

1. Click the **grid** icon in the upper right.
2. Select **Admin**.
3. Go to the **Table Metadata** tab.
4. Click **Segments** at the bottom left.

## Creating a Segment

A segment is just a special named filter or set of filters. You can create these to make sure that there is an official definition of a subset of customers, users, or products that everyone on your team can refer to consistently. For example, you might create a segment called “Active Users” that contains all the filters that are needed to correctly select active users.

To start, select the **Segments** tab, followed by the **New segment** button on the right side of the screen. Choose the appropriate table and filters for your new segment and add a title and description. When you’re done, this segment will be accessible from the filter list in the query builder when viewing this table (the segment will not be automatically applied to the table).

![Add a segment](https://cdn.metabase.com/docs/0014aa4e238a8d4e76c5b7c510e0d1bb11dfa26d50b22698bff4dd45e46243ca/AddSegment.png?w=1736&h=508)

Now you’ll be looking at the segment builder, which is a limited version of the query builder, with only the option to add filters. Add your filter(s) as you would in the query builder, and then give your segment a name and a description (these will be visible in the query builder filter dropdown after you’ve saved). If you want to test out your segment in the query builder before you save it, just click the Preview button, which will open a new query builder window with your segment applied.

![Creating a segment](https://cdn.metabase.com/docs/af19dd403bae7b763e7ba3d308a2dc72b21064872f31744a39ce715c78e68f02/CreateSegment.png?w=1728&h=1394)

Once you’re done, click **Save changes**. Now your new segment will appear in the segments list of your table.

![Finished segment](https://cdn.metabase.com/docs/6628fed357c2dea0ece18c779cae87d7a50b0e7fcf3b8c57b668c12b390c65b3/FinishedSegment.png?w=1728&h=448)

If you exit the Admin Panel and try asking a new question, then click on the button to add a filter, you’ll see your segment at the top of the list.

![Segment in dropdown](https://cdn.metabase.com/docs/be1a9cf2386211c5702182cb4156469b021b6b20ff8e57a9e1c379d4286044ea/Segment.png?w=628&h=457)

## Editing and retiring segments

You can edit and retire segments from the Table Metadata screen in the Admin Panel. Select the table with the segment you’re looking for, and click the ellipsis (…) icon to the right of that segment.

![Segment Actions](https://cdn.metabase.com/docs/9ca8925a70a72d4b0341caa7778f6f52aa75df18ca68b60529b04ede696eafc7/SegmentActions.png?w=492&h=480)

When editing a segment, you’ll be required to leave a note about why you’re changing it, just so everyone can understand why things are different. If any user is the creator of a saved question or dashboard that utilized the segment you’ve edited, they’ll receive an email letting them know that things have changed, along with the explanation that you write in this box.

![Edit message](https://cdn.metabase.com/docs/f6d01002c84ac599cfd58c1541e5207c2a0a3c78d572f3f4dd6d6a6b1c11ce68/EditMessage.png?w=1222&h=476)

Retiring a segment will make it no longer selectable from the query builder. However, **it won’t break existing saved questions that depend on that segment**.

Lastly, you can also view the revision history for each segment from the actions list.

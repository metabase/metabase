---
title: "Creating an RDS database on AWS"
summary: Create a PostgreSQL database on Amazon RDS and use it as your Metabase application database.
redirect_from:
  - /docs/latest/operations-guide/creating-RDS-database-on-AWS
---

# Creating an RDS database on AWS

If you want to move from using Metabase just for testing to something that is ready for the big time, you should use PostgreSQL for your application database. Here's a high-level view of Metabase deployed with a dedicated application database.

![high level architecture diagram](https://cdn.metabase.com/docs/ec085aa72e1e2d836e551e0135af2eee8d43d26dcb7296e506e2fde1aef9f5ad/Metabase-AWS-SI.png?w=832&h=515)

## Create a database

In AWS, enter RDS in the search box or select RDS from the dropdown button on the top left of the page. Once inside RDS, click on the **Create database** button.

Select PostgreSQL as the engine type. We'll choose the latest version available in AWS at the time of writing (12.4-R1).

Templates: you can leave "Production" selected, or choose any other option that better suits your needs.

Settings: type a unique **DB instance identifier** for your database. You'll need the username and master password to configure the environment variables in Metabase.

![RDS Templates Section](https://cdn.metabase.com/docs/0909f9e840937fc3c18513491e9d41e4327688d2e71fefdff16ae91bae59971e/RDSPostgresSettings.png?w=760&h=616)

Instance size: the sizing of the RDS instance depends on the number of Metabase instances that will be connected to this database, the number of simultaneous users who are using Metabase, and the number of questions, dashboards, and configurations that are saved. To start, a `t3.small` is a good choice.

![RDS Instance size](https://cdn.metabase.com/docs/17439866e9a3d19f0a9b136bf73c22a9c4a745c20efb96790bdb6822ef163a8b/RDSInstanceSize.png?w=760&h=378)

Availability & Durability: on production deployments, you **should** be using a Multi-AZ (Availability Zone) cluster, as this will ensure that the database does not go down in case there is an issue on a single availability zone.

![RDS MultiAZ](https://cdn.metabase.com/docs/ee91aa22f6d9bb8aab4c52ad549ce3fa6c77b40f6275fbe7ba0500bc1189c64c/RDSMultiAZ.png?w=761&h=212)

Connectivity:

- Ensure that you are deploying the database in the same VPC as the one you deployed the Metabase instance/s, otherwise they won't be able to see each other.
- Create a **VPC security group**, as you will need to grant access from the Metabase instance/s to the database on the port that listens for connections.
  ![RDS VPC Security Groups](https://cdn.metabase.com/docs/b4e59cc93a238af7e97097d2452c2229eda6c7c949db6d5a8ddfdcd8e8cd7ce5/RDSVPCSecurityGroup.png?w=757&h=776)

Additional configuration:

- Enter `metabase` as the **Initial database name**. Metabase will use this database for all of its configurations.
- You can also configure the backup window in case you need to restore the backups at some point in time.

![RDS Initial Database](https://cdn.metabase.com/docs/67425263bb37670e06677020b75785a6af47e88b5933f30d5ca8bf54866dede8/RDSInitialDatabase.png?w=759&h=754)

When you've completed all these configurations, click on the **Create database** button on the lower right part of the page and wait for the database to be created (which can take several minutes).

## Set up security

Once the database status is `Available`, you need to click on the DB identifier:

![RDS DB Identifier](https://cdn.metabase.com/docs/d64a17dd7a3e328dba3fe3b94f3dad2f28052e30f92c599e4f64787ccce7138e/RDSDBIdentifier.png?w=1490&h=216)

On the page that appears after you click on the database identifier, you will see on the center of the page the **Connectivity & Security** section. This section will provide you with the **Endpoint** that Metabase needs to connect to the application database we just created.

![RDS Connection Data](https://cdn.metabase.com/docs/a8c08e107c9b0e4d81bf9f2c5270e1846e93c6d8206d117dbef48aa37e606c4a/RDSConnectionData.png?w=1475&h=488)

In the **Security group rules** section, you'll see the Security Group that was created, but the group will have a rule that allows only one IP address to access the database.

![RDS Security Group Rules](https://cdn.metabase.com/docs/e5ce634e6292e387a4503279534d00f3426491ebe8e525d121207cb28be20e1d/RDSSecurityGroupRules.png?w=978&h=238)

To configure the rule for the database, select the **CIDR/IP - Inbound** rule, then click on the **Inbound rules** tab on the lower part of the page.

![RDS Security Group Rules](https://cdn.metabase.com/docs/a19c57620fe0927773edb75548cbc0277ee6138b93790cc0a9aa64332e4d0584/RDSInboundRule.png?w=1610&h=876)

When you click on Inbound Rules, you need to click on **Edit Inbound Rules** button that appears on the right side of the section.

![RDS Edit Inbound Rule](https://cdn.metabase.com/docs/d14a2610deb322d3941ea12aba6f6cf98a958d590f1dd3efa7d6444ff6fcc6a9/RDSEditInboundRule.png?w=1565&h=293)

On the edit page, you need to delete the IP address that appears as default, then add the security group for the server you're running Metabase on (the Security group name will have the keyword AWSEBSecurityGroup in its name). Once you add this security group, click the **Save rules** button.

![RDS Edit Inbound Rule](https://cdn.metabase.com/docs/5636c0dd93f0db9c321dbed3dea1d7c8acd12473a251e26165eb2cfeb5541129/RDSEditInboundRuleSG.png?w=1765&h=603)

## Add the RDS instance as the application database with environment variables

After having finished all the previous steps, go to your Metabase deployment and add the RDS instance as the Application Database with [Environment variables](../configuring-metabase/environment-variables.md).

<div align="center">

<img src="src/main/resources/icon.svg" width="112" alt="Azure Blob Storage File Panel icon">

# ☁️ Azure Blob Storage File Panel

**Browse Azure Blob Storage like a local folder, right inside [Nuclr Commander](https://nuclr.dev)** 🚀

![License](https://img.shields.io/badge/license-Apache--2.0-3a9be8?style=for-the-badge)
![Sign-in](https://img.shields.io/badge/sign--in-Microsoft%20Entra%20ID-0d3f78?style=for-the-badge)
![Dependencies](https://img.shields.io/badge/bundled%20dependencies-none-2ea44f?style=for-the-badge)
![Languages](https://img.shields.io/badge/languages-EN%20%C2%B7%20BE%20%C2%B7%20UK-8250df?style=for-the-badge)

[✨ Features](#-what-it-does) · [🔐 Sign-in](#-authentication) · [🧭 Navigation](#-navigation) · [🛡️ Safety](#️-safe-transfers) · [🏗️ Build](#️-building) · [🧪 Tests](#-tests)

</div>

---

An official [Nuclr Commander](https://nuclr.dev) plugin that adds an `Azure`
drive entry to the file panel. 📂 Containers sit beside local folders, and the
usual function keys do the usual things.

| | |
|---|---|
| 🔑 **Signs in your way** | Microsoft Entra ID, account key, SAS token or the environment. Many tenants switch account keys off altogether, so Entra is the default. |
| 🔒 **Secrets stay out of files** | A profile holds an account name, a tenant and an endpoint. A key or token lives in memory, or in the operating system's credential store if you ask. |
| 📦 **Nothing bundled** | Request signing, XML parsing and transfer are written directly against the JDK. There is no Azure SDK in the bundle. |
| 🤖 **Agent-ready** | `azure.*` tools let an AI agent work with your blobs through your profiles, and only with your approval. |

## ✨ What It Does

| | Feature | Details |
|:-:|---|---|
| 🔑 | **Four ways to authenticate** | Microsoft Entra ID, account key, SAS token, or the ambient environment |
| 🗄️ | **Container browser** | Lists the account's containers, or opens one container directly for narrowly scoped credentials |
| 🗂️ | **Blob browser** | Virtual folders, with paged loading (a trailing `Load more...` row) for large listings |
| 📥 | **Copy out** `F5` | Blobs and whole folders to a local directory, recreating the tree |
| 📤 | **Copy in** `F5` | Local files and directories into the open folder |
| ⚡ | **Parallel transfers** | Several files at once, so many small blobs are not one round trip each |
| 🔄 | **Server-side copy** | Between two Azure panes on one profile the bytes never touch your machine |
| ✏️ | **Rename / move** `F6` | In-place rename of a blob or a whole folder |
| 📁 | **Make folder** `F7` | Writes the marker Azure's own tools use; a real directory on Data Lake Gen2 accounts |
| 🗑️ | **Delete** `F8` | Blobs and whole folders, in parallel |
| 🔎 | **Find** `Alt+F7` | Wildcard name search, streaming results, openable as a temporary panel |
| 👁️ | **Quick view** `F3` `F4` | Blobs download once to a temp file and are served from there afterwards |
| 🧩 | **Block upload** | Automatic above 64 MB, with block sizes grown so files of any size go up |
| 🔗 | **Share links** | A read-only SAS link to a blob, with an expiry you choose |
| 🤖 | **Agent tools** | `azure.*` actions let an AI agent list, read, write and copy blobs, with your approval |
| 🔁 | **Token refresh** | An expiring Entra token renews mid-session without interrupting you |
| 💾 | **Export / import** | Profiles travel with Commander's settings export |
| 🌍 | **Translated** | English, Belarusian and Ukrainian |

## 🔐 Authentication

| Mode | Best for | Needs |
|---|---|---|
| 🪪 **Microsoft Entra ID** | Work accounts, tenants with keys disabled | Azure CLI |
| 🗝️ **Account key** | Your own storage account, the emulator | Nothing |
| 🎟️ **SAS token** | Access someone delegated to you | Nothing |
| 🖥️ **Environment** | Build machines, Azure VMs, App Service | Nothing |

### 🪪 Microsoft Entra ID

The default, and the one that works on accounts where shared-key access is
disabled. The panel asks the **Azure CLI** for a storage token
(`az account get-access-token`), so a sign-in you did in a terminal already
counts, and one done here counts there. ⏰ When the sign-in has expired the
panel says so and offers to run `az login`, which opens your browser.

Set **Tenant** on the profile when your account lives in more than one.

> [!IMPORTANT]
> Your identity needs a **data role** on the storage account or container, such
> as *Storage Blob Data Reader* or *Storage Blob Data Contributor*. Being Owner
> of the account is not enough: that role manages the account, it does not read
> blobs. The panel says so when the service refuses a request for this reason.

### 🗝️ Account key

The key is prompted for the first time you open the profile in a session. You
can paste the key itself or the whole **connection string** from the portal 📋;
the account name and endpoint are read from it.

### 🎟️ SAS token

Paste a SAS token or a full SAS URL. A token issued for one container cannot
list the account's containers, so name the container in the profile and the
panel opens it directly.

> [!NOTE]
> A SAS profile cannot issue share links.

### 🖥️ Environment / managed identity

Whatever the machine already provides:

- 🧵 `AZURE_STORAGE_CONNECTION_STRING`
- 🔤 `AZURE_STORAGE_ACCOUNT` with `AZURE_STORAGE_KEY` or `AZURE_STORAGE_SAS_TOKEN`
- 🤝 a service principal: `AZURE_TENANT_ID`, `AZURE_CLIENT_ID`, `AZURE_CLIENT_SECRET`
- ☁️ the managed identity of an Azure VM or App Service

### 💾 Remembering a secret

Tick **Remember the secret on this machine** and the key or token goes to your
operating system's credential store: 🪟 Windows Credential Manager, 🍎 macOS
Keychain, or 🐧 the Secret Service on Linux. It is never written to
`profiles.json`. A saved secret is dropped the moment the service rejects it, so
rotating a key prompts for the new one.

## 🌐 Other clouds and the emulator

Set **Endpoint** on the profile for anything that is not the public cloud:

| Target | Endpoint |
|---|---|
| 🏛️ Azure US Government | `https://<account>.blob.core.usgovcloudapi.net` |
| 🏮 Azure China | `https://<account>.blob.core.chinacloudapi.cn` |
| 🧪 Azurite emulator | `http://127.0.0.1:10000/devstoreaccount1` |

A connection string for another cloud sets the endpoint by itself.

> [!NOTE]
> An Entra token is never sent over plain HTTP, except to this machine.

## 🧭 Navigation

```
☁️ Azure                    the drive entry (Alt+F1 / Alt+F2)
└── 👤 <profile>            one saved connection
    └── 🗄️ <container>      the account's containers, or straight into a pinned one
        └── 📁 <folder>/    folders, all the way down
            └── 📄 blob
```

| Where | Keys |
|---|---|
| 👤 Profile list | `F4` edit · `F7` new · `F8` remove |
| 🗄️ Inside a container | `F3` view · `F5` copy · `F6` rename/move · `F7` make folder · `F8` delete · `Alt+F7` find |

### 📁 Folders

Blob Storage has no folders unless the account has a hierarchical namespace
(Data Lake Gen2). The panel shows a folder for every name prefix, and `F7`
writes an empty blob marked `hdi_isfolder`, the same marker Storage Explorer
and azcopy write. On a hierarchical account the same request creates a real
directory.

## 🛡️ Safe transfers

A copy or a move is planned in full before any of it runs, and the plan follows
a few rules that do not bend:

- 🧾 **A move deletes only what it saw arrive.** Anything skipped, failed, or
  written by someone else in the meantime stays where it is.
- 🪞 **Nothing is copied onto itself**, and a folder never goes into itself.
- 👯 **Two items of one transfer never share a name.** Overwrite, Skip and
  Rename are about what was there before; a second incoming item gets a
  numbered name instead.
- ✂️ **A source that ends early is an error**, never a shortened blob.
- ❓ **A destination that cannot be checked is not written over.**

## 📋 Prerequisites

✅ None for account key, SAS token or environment authentication.

🧰 The **Azure CLI** is required only for Microsoft Entra ID profiles.

## 🗃️ Where things are stored

| | What | Where |
|:-:|---|---|
| 📇 | Connection profiles | `~/.nuclr/azure/profiles.json`, no secrets, safe to sync |
| 🧠 | Account keys and SAS tokens | Memory only for the session, unless you tick "remember" |
| 🔐 | Remembered secrets | The OS credential store (Credential Manager, Keychain, Secret Service) |
| 🪪 | Entra sign-in | The Azure CLI's own cache; this plugin never writes it |
| 🧹 | Viewed blobs | A temp file per blob, deleted when the plugin unloads |

## 🏗️ Building

```bash
mvn clean verify
```

📦 Produces a signed `target/filepanel-azure-<version>.zip` plus its `.sig`.

🚚 `deploy.bat` builds and copies both files into the commander's `plugins/`
directory.

## 🧪 Tests

```bash
mvn test
```

- 🎭 The suite runs against an in-memory stand-in for the Blob Storage REST API.
- ✍️ Shared Key signing is checked against the example in the Blob Storage
  documentation, and the share-link signatures against values computed
  independently.
- 🛡️ Every rule under [Safe transfers](#️-safe-transfers) has a regression test.

To also run the client against 🧪 Azurite, Microsoft's storage emulator, which
checks signatures the way the service does:

```bash
docker run -d -p 127.0.0.1:10000:10000 mcr.microsoft.com/azure-storage/azurite azurite-blob --blobHost 0.0.0.0
mvn test -Dazurite.endpoint=http://127.0.0.1:10000/devstoreaccount1
```

## 📄 License

Apache-2.0. See [LICENSE](LICENSE).

<div align="center">

Made with 💙 for people who live in two panes.

</div>

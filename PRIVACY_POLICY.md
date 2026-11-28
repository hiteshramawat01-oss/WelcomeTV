# Privacy Policy: Guest Experience TV and Guest Experience Host

_Last updated: 29 November 2026_

This policy covers two apps: **Guest Experience TV** (on the TV) and **Guest Experience Host** (on
the host's phone). Both are made by [YOUR NAME OR COMPANY] ("we").

## Summary

The apps have no ads, no analytics and no tracking. We never sell or share personal data.

- In **same-Wi-Fi mode** there is no account. Everything you enter stays on your own devices.
- In the optional **cloud mode** the host signs in with their email address. The welcome-screen
  content for the host's TVs is then stored in our database (hosted by Supabase), so the host can
  change it from anywhere. See *Cloud mode* below.

## What the apps store, and where

The host may enter: the property name and area, a guest's first name, check-out date and time,
a welcome message, house notes, nearby places, host contact details, and the guest Wi-Fi network name
and password. The host may also choose a background photo on the TV.

- This information is stored **only on the TV** (and, when the Host app is used, on the host's phone).
- The **Wi-Fi password** is stored **encrypted** with a key held in the device's secure hardware
  keystore. The **Host PIN** is never stored. Only a salted one-way hash of it is kept.
- A chosen background photo is copied into the TV app's private storage and never leaves the TV.
- The apps turn off Android cloud backup, so this information is not copied to any cloud.

## Communication between the phone and the TV

When the host pairs the Host app with the TV, the two apps talk **directly over the property's local
Wi-Fi network**. Pairing needs a one-time code shown on the TV. After that, all messages are encrypted.
The information goes only from the host's phone to the host's TV. It is never sent to us or to any
server. The TV announces itself on the local network only while the app is open.

Copies installed from our GitHub releases (not from Google Play) also check github.com for a newer
version of the app and, if you choose to update, download it from there. That request contains no
information about you, your property or your guests; GitHub sees only a normal web request.

## Cloud mode (optional)

Cloud mode is used only if the host signs in to the Host app and connects a TV under Host Mode › Cloud.

- **What is stored:** the host's email address (to sign in), and for each connected TV its name, the
  welcome-screen content (the same fields as above, including the guest Wi-Fi password), when the TV
  last checked in, and its app version. Background photos never leave the TV.
- **Where:** a database run by Supabase (supabase.com), which acts as our processor. Data is
  encrypted in transit (HTTPS). Only the signed-in host and the host's own TVs can read a TV's content.
- **Why:** only to show the host's content on the host's TVs. It is not used for anything else and is
  not shared with anyone.
- **Deleting it:** removing a TV in the Host app deletes its cloud copy. **TVs › Delete my account**
  in the Host app deletes the account and all its cloud data straight away.

## Guests

Guests only view the screen. The apps do not collect any information from guests. Scanning the Wi-Fi
QR code is handled entirely by the guest's own phone.

## Deleting data

- **Clear for next guest** (Host Mode or the Host app) removes the guest's name, message and check-out.
- Uninstalling the app, or **Settings › Apps › Guest Experience TV › Clear storage**, deletes everything
  on that device, including the encryption key.
- In cloud mode: **Remove** a TV, or **Delete my account**, in the Host app (see *Cloud mode*).

## Children

The apps are for property hosts and are not directed at children.

## Changes

If this policy changes, we will update this page and the "Last updated" date.

## Contact

[YOUR CONTACT EMAIL]

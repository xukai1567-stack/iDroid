# The iDroid name and picture

iDroid's code is free software under the GNU GPL, version 3 or later ([LICENSE](LICENSE)).
The GPL is a copyright license: it lets anyone use, change and pass on the code. It gives
no right to the project's name and picture. As section 7(e) of the GPL allows, this is an
additional term on the whole of iDroid: **its license grants no rights under trademark
law to the name "iDroid" or to the project's picture**.

The picture is the Android robot with an apple on its belly: the app's launcher icon,
its boot picture and animation, and the website's logo (`tools/gen_logo.py` and what it
writes, `app/src/io/github/xukai1567/idroid/BootAnimation.java`). The Android robot on its own is
Google's, shared under the
[Creative Commons 3.0 Attribution License](https://creativecommons.org/licenses/by/3.0/);
anyone may use the robot under that license. What is reserved is the picture as a whole,
as the sign of this project.

## What you may do

- Say what your work is and where it comes from: "based on iDroid", "a fork of iDroid",
  "works with iDroid".
- Pass on the project's own releases unchanged, with their name and icon, and build an
  unchanged tagged release from its source and pass that on under the same name.
- Write about the project, review it, teach with it, and show its name and picture when
  you do.

## What you may not do

- Put the name or the picture on a changed version: a fork, a build with other code, a
  repackaged app. Give it a name and an icon of its own.
- Use a name or a picture so close to iDroid's that people would take your work for the
  project's, or say or suggest that the project made, tested or endorses your work.
- Publish a changed version under the app's Android package name, `dev.idroid.panel`.
  Android takes the package name as the app's identity: an app with the same name can
  install as an update over the project's own.

## A fork, in practice

Change, before you publish anything built from changed code:

| What | Where |
| --- | --- |
| the app's name | `android:label` in `app/AndroidManifest.xml`, the strings that name the app in `app/res/values*/strings.xml` |
| the package name | `package` in `app/AndroidManifest.xml`, and the Java package `dev.idroid.panel` |
| the icon and the boot picture | `tools/gen_logo.py` and what it writes (`app/res/drawable/ic_launcher_*.xml`, `assets/idroid-*.svg`), `BootAnimation.java` |

Questions about using the name or the picture: open an issue.

iOS and iPhone are trademarks of Apple Inc.; Android is a trademark of Google LLC. iDroid
is not affiliated with or endorsed by Apple or Google.

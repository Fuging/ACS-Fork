/*
 *  This file is part of AndroidCodeStudio.
 *
 *  AndroidCodeStudio is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  AndroidCodeStudio is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *   along with AndroidCodeStudio.  If not, see <https://www.gnu.org/licenses/>.
 */

import com.tom.rv2ide.build.config.BuildConfig

// NOTE: no `kotlin-android` plugin here on purpose. This project uses AGP's built-in Kotlin
// support (the plugin is commented out in every other module) and applying it again fails the build.
plugins {
  id("com.android.library")
}

android {
  namespace = "${BuildConfig.packageName}.mcp"
}

dependencies {
  // Small pure-Java HTTP server, no native deps.
  implementation("org.nanohttpd:nanohttpd:2.3.1")

  implementation(libs.common.kotlin.coroutines.android)
}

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

plugins {
  id("com.android.library")
  id("kotlin-android")
}

android {
  namespace = "${BuildConfig.packageName}.mcp"

  defaultConfig {
    // cloudflared binaries are downloaded at runtime (first start) rather than
    // bundled, to keep APK size down. See CloudflaredTunnelManager.
    buildConfigField("boolean", "MCP_REQUIRE_AUTH", "true")
  }

  buildFeatures {
    buildConfig = true
  }
}

dependencies {
  implementation(projects.core.common)
  implementation(projects.core.projects)
  implementation(projects.tooling.api)

  // Minimal, pure-Java HTTP server — no native deps, works fine on Android.
  implementation("org.nanohttpd:nanohttpd:2.3.1")

  implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
  implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.6.3")

  implementation(libs.androidx.core.ktx)
  implementation(libs.androidx.appcompat)
}

package com.frederic22.hyperextreme.ui

import androidx.annotation.DrawableRes
import com.frederic22.hyperextreme.R
import com.frederic22.hyperextreme.data.UpdateChecker

internal data class AboutContributor(
    val name: String,
    val project: String,
    val role: String,
    @DrawableRes val avatar: Int,
    val platforms: List<Pair<String, String>>,
)

internal const val MaintainerCoolapkUrl = "https://www.coolapk.com/u/44199044"

internal val BranchMaintainer = AboutContributor(
    name = "年华虚度（XTG-xtg）",
    project = "HyperExtreme Alive",
    role = "分支维护",
    avatar = R.drawable.contributor_maintainer,
    platforms = listOf(
        "GitHub 仓库主页" to UpdateChecker.REPOSITORY_URL,
        "酷安主页" to MaintainerCoolapkUrl,
    ),
)

internal val OpenSourceContributors = listOf(
    AboutContributor(
        name = "Frederic22",
        project = "HyperExtreme",
        role = "原作",
        avatar = R.drawable.profile_photo,
        platforms = listOf(
            "打开Github" to DeveloperGithubUrl,
            "打开哔哩哔哩" to DeveloperBilibiliUrl,
            "打开酷安" to DeveloperCoolapkUrl,
            "查看 AGPL-3.0 许可证" to "$DeveloperGithubUrl/blob/main/LICENSE",
        ),
    ),
    AboutContributor(
        name = "AXLES",
        project = "HyperAlive",
        role = "HyperAlive",
        avatar = R.drawable.contributor_hyperalive,
        platforms = listOf(
            "打开Github" to "https://github.com/Askt-clot/HyperAlive",
            "打开酷安" to "https://www.coolapk.com/u/39588100",
            "查看许可证" to "https://github.com/Askt-clot/HyperAlive/blob/main/LICENSE",
        ),
    ),
    AboutContributor(
        name = "下北沢最速傳說",
        project = "OpenAlive",
        role = "OpenAlive",
        avatar = R.drawable.contributor_openalive,
        platforms = listOf(
            "打开Github" to "https://github.com/Maga-King/OpenAlive",
            "打开酷安" to "https://www.coolapk.com/u/24655132",
            "查看 MIT 许可证" to "https://github.com/Maga-King/OpenAlive/blob/main/LICENSE",
            "查看第三方资源声明" to "https://github.com/Maga-King/OpenAlive/blob/main/THIRD_PARTY.md",
        ),
    ),
    AboutContributor(
        name = "7513",
        project = "FadeCraft 熄屏幻术",
        role = "熄屏动画",
        avatar = R.drawable.contributor_fadecraft,
        platforms = listOf(
            "打开Github" to "https://github.com/Xposed-Modules-Repo/io.github.lubenjian88.fadecraft",
        ),
    ),
)

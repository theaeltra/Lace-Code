package io.github.theaeltra.lacecode.agent

import androidx.annotation.StringRes
import io.github.theaeltra.lacecode.R
import org.json.JSONArray
import org.json.JSONObject

/** A way of working that comes with the built-in agent. The user starts it with /[name]. */
internal class Skill(val name: String, @StringRes val about: Int)

internal class SkillGroup(@StringRes val title: Int, val skills: List<Skill>)

/** The agent has the same list, in crates/lace-agent/src/skills.rs. */
internal val SKILLS = listOf(
    SkillGroup(
        R.string.skills_build,
        listOf(
            Skill("poteto-mode", R.string.skill_poteto_mode),
            Skill("figure-it-out", R.string.skill_figure_it_out),
            Skill("architect", R.string.skill_architect),
            Skill("arena", R.string.skill_arena),
            Skill("sharpen", R.string.skill_sharpen),
            Skill("reframe", R.string.skill_reframe),
            Skill("in-your-own-words", R.string.skill_in_your_own_words),
        ),
    ),
    SkillGroup(
        R.string.skills_understand,
        listOf(
            Skill("how", R.string.skill_how),
            Skill("why", R.string.skill_why),
            Skill("teach", R.string.skill_teach),
            Skill("bro", R.string.skill_bro),
            Skill("ketchup", R.string.skill_ketchup),
        ),
    ),
    SkillGroup(
        R.string.skills_check,
        listOf(
            Skill("blast-radius", R.string.skill_blast_radius),
            Skill("interrogate", R.string.skill_interrogate),
            Skill("benchmark-checklist", R.string.skill_benchmark_checklist),
            Skill("tdd", R.string.skill_tdd),
            Skill("correct", R.string.skill_correct),
            Skill("create-verification-skill", R.string.skill_create_verification_skill),
            Skill("maintain-verification-skill", R.string.skill_maintain_verification_skill),
            Skill("create-formal-verification-skill", R.string.skill_create_formal_verification_skill),
            Skill("maintain-formal-verification-skill", R.string.skill_maintain_formal_verification_skill),
        ),
    ),
    SkillGroup(
        R.string.skills_write,
        listOf(
            Skill("technical-writing", R.string.skill_technical_writing),
            Skill("unslop", R.string.skill_unslop),
            Skill("no-comments", R.string.skill_no_comments),
            Skill("no-prose", R.string.skill_no_prose),
            Skill("typescript-best-practices", R.string.skill_typescript_best_practices),
        ),
    ),
    SkillGroup(
        R.string.skills_learn,
        listOf(
            Skill("show-me-your-work", R.string.skill_show_me_your_work),
            Skill("reflect", R.string.skill_reflect),
            Skill("automate-me", R.string.skill_automate_me),
        ),
    ),
)

/** Tells the agent which skills the user has left on. Without this it uses none. */
internal fun JSONObject.withSkills(isOn: Boolean, off: Set<String>): JSONObject =
    if (isOn) put("skills", JSONObject().put("off", JSONArray(off.sorted()))) else this

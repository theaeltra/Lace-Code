package io.github.theaeltra.lacecode.workbench

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.agent.SKILLS
import io.github.theaeltra.lacecode.theme.LaceTheme

/** Turns the skills of the built-in agent on and off, all of them or one by one. */
@Composable
internal fun SkillsDialog(workbench: Workbench) {
    val state = workbench.state
    CardDialog(
        onDismissRequest = workbench::closeSkills,
        title = { Text(stringResource(R.string.agent_skills)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Hint(R.string.skills_help)
                SwitchRow(stringResource(R.string.use_skills), null, state.hasSkills, workbench::useSkills)
                if (state.hasSkills) {
                    for (group in SKILLS) {
                        Text(
                            text = stringResource(group.title),
                            modifier = Modifier.padding(top = 12.dp, bottom = 4.dp).semantics { heading() },
                            color = LaceTheme.colors["foreground"],
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        for (skill in group.skills) {
                            SwitchRow("/${skill.name}", stringResource(skill.about), skill.name !in state.skillsOff) {
                                workbench.useSkill(skill.name, it)
                            }
                        }
                    }
                    Column(Modifier.padding(top = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Hint(R.string.skills_cost)
                        Hint(R.string.skills_credit)
                    }
                }
            }
        },
        dismissButton = { TextAction(R.string.close, onClick = workbench::closeSkills) },
    )
}

@Composable
private fun SwitchRow(name: String, about: String?, isOn: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .toggleable(isOn, role = Role.Switch, onValueChange = onChange)
            .heightIn(min = 48.dp)
            .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(name, color = LaceTheme.colors["foreground"], fontSize = 14.sp)
            if (about != null) {
                Text(
                    text = about,
                    color = LaceTheme.colors["descriptionForeground"],
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                )
            }
        }
        Switch(checked = isOn, onCheckedChange = null)
    }
}

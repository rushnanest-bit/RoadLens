package com.roadlens.app.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.domain.model.DefectSeverity
import com.roadlens.app.domain.model.RoadDefectClass
import com.roadlens.app.domain.util.effectiveClassId
import com.roadlens.app.domain.util.effectiveClassName
import com.roadlens.app.domain.util.isRelabelled

/**
 * Reviewer controls for Stage 2B: classification relabelling, severity assignment/clearing,
 * and reviewer notes editing/clearing.
 * Strictly under 200 lines per project engineering rules.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ReviewControlsSection(
    event: DetectionEventEntity,
    isSaving: Boolean,
    onRelabel: (RoadDefectClass) -> Unit,
    onAssignSeverity: (DefectSeverity) -> Unit,
    onClearSeverity: () -> Unit,
    onUpdateNotes: (String) -> Unit,
    onClearNotes: () -> Unit,
    modifier: Modifier = Modifier
) {
    val brandNavy = Color(0xFF0B1F3A)
    val effectiveClassId = event.effectiveClassId
    val originalClass = remember(event.classId) { RoadDefectClass.fromClassId(event.classId) }
    val currentSeverity = DefectSeverity.fromDbValue(event.severity)
    var notesDraft by remember(event.eventId, event.notes) { mutableStateOf(event.notes.orEmpty()) }
    val normalizedDraft = notesDraft.takeIf { it.isNotBlank() }
    val normalizedStored = event.notes?.takeIf { it.isNotBlank() }
    val hasNoteChanges = normalizedDraft != normalizedStored

    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Classification Correction", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = brandNavy)
                if (event.isRelabelled && originalClass != null) {
                    TextButton(
                        onClick = { if (!isSaving) onRelabel(originalClass) },
                        enabled = !isSaving,
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                    ) {
                        Text("Revert to AI (${originalClass.code})", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Color(0xFF0EA5A4))
                    }
                }
            }
            Text(
                text = "Current: ${event.effectiveClassName} • Original AI: ${event.className}",
                fontSize = 11.sp,
                color = Color(0xFF64748B)
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                RoadDefectClass.validClasses.forEach { defectClass ->
                    val selected = defectClass.classId == effectiveClassId
                    FilterChip(
                        selected = selected,
                        enabled = !isSaving,
                        onClick = { if (!isSaving && !selected) onRelabel(defectClass) },
                        label = { Text(formatDefectClassFilterLabel(defectClass), fontSize = 11.sp) }
                    )
                }
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Severity Assignment", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = brandNavy)
                if (currentSeverity != null) {
                    TextButton(
                        onClick = { if (!isSaving) onClearSeverity() },
                        enabled = !isSaving,
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                    ) {
                        Text("Clear Severity", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Color(0xFFDC2626))
                    }
                }
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                DefectSeverity.entries.forEach { severity ->
                    val selected = severity == currentSeverity
                    FilterChip(
                        selected = selected,
                        enabled = !isSaving,
                        onClick = { if (!isSaving && !selected) onAssignSeverity(severity) },
                        label = { Text(severity.name, fontSize = 11.sp) }
                    )
                }
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Reviewer Notes", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = brandNavy)
            OutlinedTextField(
                value = notesDraft,
                onValueChange = { notesDraft = it },
                enabled = !isSaving,
                placeholder = { Text("Add field verification notes...", fontSize = 12.sp) },
                minLines = 2,
                maxLines = 4,
                modifier = Modifier.fillMaxWidth()
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                Button(
                    onClick = { if (!isSaving && hasNoteChanges) onUpdateNotes(notesDraft) },
                    enabled = !isSaving && hasNoteChanges,
                    colors = ButtonDefaults.buttonColors(containerColor = brandNavy),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Save Notes", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                }
                if (!event.notes.isNullOrBlank()) {
                    OutlinedButton(
                        onClick = { if (!isSaving) onClearNotes() },
                        enabled = !isSaving,
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Text("Clear Notes", color = Color(0xFFDC2626), fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
        Spacer(Modifier.height(2.dp))
    }
}

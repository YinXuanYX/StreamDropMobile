package dev.streamdroplet.ui.settings

import android.content.Intent
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.streamdroplet.R
import dev.streamdroplet.domain.SessionState
import dev.streamdroplet.signin.SessionStore
import dev.streamdroplet.signin.SignInActivity
import dev.streamdroplet.ui.components.SdSurfaceCard
import dev.streamdroplet.ui.theme.StreamDropletTheme
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun AccountSection() {
    val context = LocalContext.current
    val store = remember(context) { SessionStore.get(context.applicationContext) }
    val session by store.state.collectAsState(initial = null)
    val signedIn = session is SessionState.SignedIn
    val scope = rememberCoroutineScope()

    SettingsSection(R.string.settings_section_account) {
        SdSurfaceCard(Modifier.fillMaxWidth(), shape = RoundedCornerShape(18.dp), contentPadding = PaddingValues(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                val dot = if (signedIn) StreamDropletTheme.colors.success.solid else MaterialTheme.colorScheme.outline
                Box(Modifier.size(10.dp).clip(CircleShape).background(dot))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = stringResource(if (signedIn) R.string.account_signed_in else R.string.account_signed_out),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.testTag("account-status")
                    )
                    Text(
                        text = stringResource(if (signedIn) R.string.account_signed_in_help else R.string.account_signed_out_help),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            when (session) {
                is SessionState.SignedOut -> AccountButton(R.string.account_sign_in, "account-sign-in") {
                    context.startActivity(Intent(context, SignInActivity::class.java))
                }
                is SessionState.SignedIn -> AccountButton(R.string.account_sign_out, "account-sign-out") {
                    scope.launch { withContext(NonCancellable) { store.signOut() } }
                }
                null -> Unit
            }
        }
    }
}

@Composable
private fun AccountButton(@StringRes label: Int, tag: String, onClick: () -> Unit) {
    FilledTonalButton(
        onClick = onClick,
        modifier = Modifier
            .padding(top = 16.dp)
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .testTag(tag)
    ) {
        Text(stringResource(label))
    }
}

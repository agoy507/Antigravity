package id.vern.antigravity.ui.components

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.OpenInBrowser
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import coil.compose.AsyncImage
import id.vern.antigravity.R
import id.vern.antigravity.ui.theme.AntigravityBlue
import id.vern.antigravity.ui.theme.AntigravityGreen

/**
 * FORK (rombak 2026-12-02): dialog ini tidak lagi menjalankan OAuth sendiri.
 * Login dilakukan binary resmi Google (`agy acp --login`):
 *  - tombol "Start CLI Login" menjalankan proses CLI; CLI mencetak URL auth yang
 *    ditangkap aplikasi dan ditampilkan di sini,
 *  - pengguna membuka URL di browser, lalu menempel kode otorisasi; kode itu
 *    HANYA diteruskan ke stdin proses CLI (onConfirmCode) — aplikasi tidak
 *    menukar kode dan tidak menerima JSON token.
 */
@Composable
fun GoogleSignInDialog(
    userEmail: String? = null,
    userName: String? = null,
    userPicture: String? = null,
    isAuthenticating: Boolean = false,
    authError: String? = null,
    pendingAuthUrl: String? = null,
    cliDetectedEmail: String? = null,
    isCliLoginRunning: Boolean = true,
    onDismissRequest: () -> Unit,
    onLaunchSignIn: (String?) -> Unit,
    onConfirmCode: ((String) -> Unit)? = null
) {
    val isLoggedIn = userEmail != null &&
        !isAuthenticating &&
        !isCliLoginRunning &&
        pendingAuthUrl.isNullOrBlank() &&
        authError.isNullOrBlank()
    val context = LocalContext.current
    var emailHint by remember { mutableStateOf("") }
    var authCode by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismissRequest,
        properties = DialogProperties(
            dismissOnBackPress = true,
            dismissOnClickOutside = true,
            usePlatformDefaultWidth = false
        ),
        modifier = Modifier
            .widthIn(max = 420.dp)
            .fillMaxWidth(0.92f)
            .wrapContentHeight(),
        shape = RoundedCornerShape(16.dp),
        icon = {
            if (isLoggedIn) {
                Icon(
                    imageVector = Icons.Default.CheckCircle,
                    contentDescription = stringResource(R.string.google_signin_success_title),
                    tint = AntigravityGreen,
                    modifier = Modifier.size(48.dp)
                )
            } else {
                Image(
                    painter = painterResource(id = R.drawable.ic_launcher_logo),
                    contentDescription = stringResource(id = R.string.google_signin_title),
                    modifier = Modifier.size(48.dp)
                )
            }
        },
        title = {
            Text(
                text = if (isLoggedIn) stringResource(R.string.google_signin_success_title) else stringResource(id = R.string.google_signin_title),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold
            )
        },
        text = {
            DialogBlurEffect()
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .wrapContentHeight()
            ) {
                if (isLoggedIn) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = AntigravityGreen.copy(alpha = 0.12f),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(14.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(44.dp)
                                    .clip(CircleShape)
                                    .background(AntigravityGreen.copy(alpha = 0.2f)),
                                contentAlignment = Alignment.Center
                            ) {
                                if (!userPicture.isNullOrBlank()) {
                                    AsyncImage(
                                        model = userPicture,
                                        contentDescription = userName,
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier.fillMaxSize()
                                    )
                                } else {
                                    Icon(
                                        imageVector = Icons.Default.AccountCircle,
                                        contentDescription = null,
                                        tint = AntigravityGreen,
                                        modifier = Modifier.size(28.dp)
                                    )
                                }
                            }

                            Spacer(modifier = Modifier.width(12.dp))

                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = stringResource(R.string.google_signin_account_connected),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Spacer(modifier = Modifier.height(2.dp))
                                Text(
                                    text = userName?.ifBlank { "Google User" } ?: "Google User",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = stringResource(R.string.google_signin_token_saved),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                } else {
                    Text(
                        text = stringResource(id = R.string.google_signin_desc),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    Spacer(modifier = Modifier.height(16.dp))

                    if (!isAuthenticating && pendingAuthUrl.isNullOrBlank()) {
                        // State A: belum ada proses login — isi email (opsional, hanya
                        // untuk tampilan) lalu mulai login CLI resmi.
                        OutlinedTextField(
                            value = emailHint,
                            onValueChange = { emailHint = it },
                            label = { Text(stringResource(id = R.string.google_signin_email_hint_label)) },
                            placeholder = { Text(stringResource(id = R.string.google_signin_email_hint_placeholder)) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        Button(
                            onClick = { onLaunchSignIn(emailHint.trim().takeIf { it.isNotBlank() }) },
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = AntigravityBlue
                            )
                        ) {
                            Icon(
                                imageVector = Icons.Default.OpenInBrowser,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(text = stringResource(id = R.string.google_signin_btn), fontWeight = FontWeight.Bold)
                        }
                    } else {
                        // State B: proses login CLI berjalan.
                        if (!pendingAuthUrl.isNullOrBlank()) {
                            Button(
                                onClick = {
                                    try {
                                        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(pendingAuthUrl)).apply {
                                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                        }
                                        context.startActivity(intent)
                                    } catch (e: Exception) {}
                                },
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(12.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = AntigravityBlue
                                )
                            ) {
                                Icon(
                                    imageVector = Icons.Default.OpenInBrowser,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(text = stringResource(id = R.string.google_signin_open_browser), fontWeight = FontWeight.Bold)
                            }
                            Spacer(modifier = Modifier.height(12.dp))
                            OutlinedTextField(
                                value = authCode,
                                onValueChange = { authCode = it },
                                label = { Text(stringResource(id = R.string.google_signin_code_label)) },
                                placeholder = { Text(stringResource(id = R.string.google_signin_code_placeholder)) },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            Spacer(modifier = Modifier.height(12.dp))
                            Button(
                                onClick = {
                                    val code = authCode.trim()
                                    if (code.isNotEmpty()) {
                                        onConfirmCode?.invoke(code)
                                        authCode = ""
                                    }
                                },
                                // Tombol kirim hanya aktif bila proses login CLI
                                // benar-benar masih berjalan; bila proses sudah
                                // mati, menekan tombol ini hanya akan gagal.
                                enabled = authCode.isNotBlank() && isCliLoginRunning,
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(12.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = AntigravityBlue
                                )
                            ) {
                                Text(text = stringResource(id = R.string.google_signin_submit), fontWeight = FontWeight.Bold)
                            }
                            if (!isCliLoginRunning) {
                                Spacer(modifier = Modifier.height(10.dp))
                                Text(
                                    text = stringResource(id = R.string.google_signin_no_login_process),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error
                                )
                            }
                            if (!cliDetectedEmail.isNullOrBlank()) {
                                Spacer(modifier = Modifier.height(10.dp))
                                Text(
                                    text = stringResource(id = R.string.google_signin_detected_email, cliDetectedEmail),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        } else {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.padding(horizontal = 4.dp)
                            ) {
                                CircularProgressIndicator(
                                    strokeWidth = 2.dp,
                                    color = AntigravityBlue,
                                    modifier = Modifier.size(14.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = stringResource(id = R.string.google_signin_waiting_url),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = AntigravityBlue
                                )
                            }
                        }
                    }

                    if (isAuthenticating) {
                        Spacer(modifier = Modifier.height(14.dp))
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(horizontal = 4.dp)
                        ) {
                            CircularProgressIndicator(
                                strokeWidth = 2.dp,
                                color = AntigravityBlue,
                                modifier = Modifier.size(14.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = stringResource(R.string.google_signin_waiting),
                                style = MaterialTheme.typography.bodySmall,
                                color = AntigravityBlue
                            )
                        }
                    }

                    if (!authError.isNullOrBlank()) {
                        Spacer(modifier = Modifier.height(10.dp))
                        Text(
                            text = authError,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
            }
        },
        confirmButton = {}
    )
}

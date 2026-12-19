package org.triaevum.android;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.Settings;
import android.util.Log;

/**
 * Centraliza o pedido da permissão "Permitir gerenciar todos os arquivos"
 * (MANAGE_EXTERNAL_STORAGE) no Android 11+ e das permissões clássicas de
 * armazenamento no Android 10. Funciona do Android 10 até o 17.
 */
public final class TriAevumStoragePermission {
    private static final String TAG = "TriAevumStorage";

    private TriAevumStoragePermission() {}

    /** true se o app já pode ler/escrever por caminho direto no armazenamento compartilhado. */
    public static boolean hasAccess(Context context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return Environment.isExternalStorageManager();
        }
        return context.checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
            && context.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
    }

    /**
     * Abre a tela certa para o usuário conceder o acesso. O resultado volta em
     * onActivityResult (Android 11+) ou onRequestPermissionsResult (Android 10).
     * Retorna false se nenhuma tela de configuração pôde ser aberta.
     */
    public static boolean request(Activity activity, int requestCode) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            activity.requestPermissions(new String[] {
                android.Manifest.permission.READ_EXTERNAL_STORAGE,
                android.Manifest.permission.WRITE_EXTERNAL_STORAGE
            }, requestCode);
            return true;
        }

        Uri pkg = Uri.parse("package:" + activity.getPackageName());

        // 1) Tela específica do app (padrão do Android 11+).
        try {
            Intent i = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, pkg);
            activity.startActivityForResult(i, requestCode);
            return true;
        } catch (Exception e) {
            Log.w(TAG, "Tela por app indisponível, tentando a lista geral", e);
        }

        // 2) Lista geral "Acesso a todos os arquivos" (alguns fabricantes só têm esta).
        try {
            Intent i = new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION);
            activity.startActivityForResult(i, requestCode);
            return true;
        } catch (Exception e) {
            Log.w(TAG, "Lista geral indisponível, abrindo detalhes do app", e);
        }

        // 3) Último recurso: detalhes do app, o usuário procura "Permissões > Arquivos".
        try {
            Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkg);
            activity.startActivityForResult(i, requestCode);
            return true;
        } catch (Exception e) {
            Log.e(TAG, "Nenhuma tela de configuração abriu", e);
        }
        return false;
    }
}

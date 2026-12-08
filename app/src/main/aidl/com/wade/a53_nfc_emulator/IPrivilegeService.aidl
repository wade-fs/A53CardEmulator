package com.wade.a53_nfc_emulator;

interface IPrivilegeService {
    void destroy() = 16777114;
    int grantSecureSettings(String packageName) = 1;
}

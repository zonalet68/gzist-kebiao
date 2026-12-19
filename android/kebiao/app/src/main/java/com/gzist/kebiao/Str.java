package com.gzist.kebiao;

import java.nio.charset.StandardCharsets;

/**
 * 敏感字符串运行时解码（XOR 混淆，防反编译直接读到明文常量）
 * 仅用于提高静态分析门槛，不构成真正的机密保护
 */
final class Str {

    private static final byte[] K = {75, 98, 65, 99, 107, 33, 50, 48};

    private static final int[] AUTH = {35,22,53,19,24,27,29,31,34,6,50,77,12,91,91,67,63,76,36,7,30,15,81,94,100,14,56,22,10,81,97,85,57,20,36,17};
    private static final int[] SERVICE = {35,22,53,19,24,27,29,31,33,21,111,4,17,72,65,68,101,7,37,22,69,66,92,31,56,17,46,76,7,88,91,95,63,14,46,4,2,79};
    private static final int[] KB = {35,22,53,19,24,27,29,31,33,21,111,4,17,72,65,68,101,7,37,22,69,66,92,31,33,21,38,15,19,85,29,91,41,1,57,76,19,82,89,82,40,26,12,12,9,72,94,85,20,1,57,59,24,106,80,30,35,22,44,15};
    private static final int[] HOST = {33,21,111,4,17,72,65,68,101,7,37,22,69,66,92};
    private static final int[] PREFS = {32,0,30,19,25,68,84,67};
    private static final int[] ALIAS = {32,0,30,2,8,66,93,69,37,22,30,8,14,88};
    private static final int[] SIG = {127,80,123,91,94,27,115,6,113,33,7,89,94,100,8,1,115,88,114,86,81,25,3,10,15,84,123,32,47,27,112,117,113,80,5,89,95,100,8,113,13,88,114,33,81,24,7,10,120,38,123,80,94,27,113,2,113,36,120,89,95,103,8,3,123,88,119,38,81,23,2,10,122,86,123,33,47,27,4,5,113,84,115,89,93,96,8,116,9,88,114,34,81,100,115};

    // 登录流程 API 结构（防反编译直接读出接口路径和参数名）
    private static final int[] L_LOGIN = {100,14,46,4,2,79,13,67,46,16,55,10,8,68,15};
    private static final int[] L_KAPTCHA = {100,9,32,19,31,66,90,81};
    private static final int[] L_TICKETS = {100,20,112,76,31,72,81,91,46,22,50};
    private static final int[] F_USER = {62,17,36,17,5,64,95,85,118};
    private static final int[] F_PASS = {59,3,50,16,28,78,64,84,118};
    private static final int[] F_SERVICE = {56,7,51,21,2,66,87,13};
    private static final int[] F_ID = {34,6,124};
    private static final int[] F_CODE = {40,13,37,6,86};
    private static final int[] J_TICKET = {63,11,34,8,14,85};
    private static final int[] J_UID = {62,11,37};
    private static final int[] J_CONTENT = {40,13,47,23,14,79,70};
    private static final int[] J_DATA = {47,3,53,2};
    private static final int[] J_CODE = {40,13,37,6};

    // 课表请求参数结构
    private static final int[] P_XNM = {51,12,44,94};
    private static final int[] P_XQM = {109,26,48,14,86};
    private static final int[] P_DOTYPE = {109,6,46,55,18,81,87,13,42,18,49};
    private static final int[] P_XH = {109,26,41,94};
    private static final int[] P_KBLX = {109,9,35,15,19,28,3};
    private static final int[] P_ZS = {109,24,50,94};

    // 服务端错误码
    private static final int[] E_CODEFALSE = {8,45,5,38,45,96,126,99,14};
    private static final int[] E_PASSERROR = {27,35,18,48,46,115,96,127,25};
    private static final int[] E_NOUSER = {5,45,20,48,46,115};
    private static final int[] E_USERLOCK = {30,49,4,49,39,110,113,123};
    private static final int[] E_TWOVERIFY = {31,53,14,53,46,115,123,118,18};

    private Str() {}

    private static String s(int[] enc) {
        byte[] b = new byte[enc.length];
        for (int i = 0; i < enc.length; i++) {
            b[i] = (byte) (enc[i] ^ K[i % K.length]);
        }
        return new String(b, StandardCharsets.UTF_8);
    }

    static String auth()     { return s(AUTH); }
    static String service()  { return s(SERVICE); }
    static String kb()       { return s(KB); }
    static String host()     { return s(HOST); }
    static String prefs()    { return s(PREFS); }
    static String alias()    { return s(ALIAS); }
    static String sig()      { return s(SIG); }

    static String loginPath()  { return s(L_LOGIN); }
    static String kaptchaPath(){ return s(L_KAPTCHA); }
    static String ticketsPath(){ return s(L_TICKETS); }
    static String fieldUser()  { return s(F_USER); }
    static String fieldPass()  { return s(F_PASS); }
    static String fieldService(){ return s(F_SERVICE); }
    static String fieldId()    { return s(F_ID); }
    static String fieldCode()  { return s(F_CODE); }
    static String jTicket()    { return s(J_TICKET); }
    static String jUid()       { return s(J_UID); }
    static String jContent()   { return s(J_CONTENT); }
    static String jData()      { return s(J_DATA); }
    static String jCode()      { return s(J_CODE); }

    static String pXnm()    { return s(P_XNM); }
    static String pXqm()    { return s(P_XQM); }
    static String pDoType() { return s(P_DOTYPE); }
    static String pXh()     { return s(P_XH); }
    static String pKblx()   { return s(P_KBLX); }
    static String pZs()     { return s(P_ZS); }

    static String eCodefalse() { return s(E_CODEFALSE); }
    static String ePasserror() { return s(E_PASSERROR); }
    static String eNouser()    { return s(E_NOUSER); }
    static String eUserlock()  { return s(E_USERLOCK); }
    static String eTwoVerify() { return s(E_TWOVERIFY); }
}

package water.clean;

import static water.testkit.Check.equal;
import static water.testkit.Check.isTrue;

import water.testkit.Test;

class PseudonymizerTest {

    @Test void sealsDeterministicallyAndUnsealsExactOriginalValues() {
        Pseudonymizer p = new Pseudonymizer();
        String key = "sk" + "-test1234567890abcdefghij";
        String db = "postgres" + "://app:Pass9988@db.local:5432/main";
        String input = "Connect using " + key + " and " + db + " (backup also uses " + key + "). Contact ops@example.com.";

        Pseudonymizer.Sealed sealed = p.seal(input, true);
        equal(3, sealed.secretsSealed(), "three secret occurrences sealed");
        equal(1, sealed.personalSealed(), "one email sealed");
        isTrue(!sealed.text().contains(key), "API key removed");
        isTrue(!sealed.text().contains("Pass9988"), "DB password removed");
        isTrue(!sealed.text().contains("ops@example.com"), "email removed");
        isTrue(sealed.text().contains("<API_KEY_1>") && sealed.text().contains("<DB_URL_1>") && sealed.text().contains("<EMAIL_1>"),
                "clean semantic placeholders: " + sealed.text());

        // Same key appearing twice got the exact same placeholder <API_KEY_1>
        equal(3, p.size(), "3 distinct values mapped in RAM");

        String aiReply = "Rotate <API_KEY_1>, update <DB_URL_1>, and email <EMAIL_1>. Ignore unknown <OTHER_9>.";
        Pseudonymizer.Unsealed unsealed = p.unseal(aiReply);
        equal(3, unsealed.restored(), "all 3 known placeholders restored");
        isTrue(unsealed.text().contains(key) && unsealed.text().contains(db) && unsealed.text().contains("ops@example.com"),
                "original values restored locally: " + unsealed.text());
        isTrue(unsealed.text().contains("<OTHER_9>"), "unknown placeholders untouched");

        p.clear();
        equal(0, p.size(), "RAM map wiped cleanly");
        equal(0, p.unseal("<API_KEY_1>").restored(), "cannot unseal after wipe");
    }

    @Test void respectsIncludePersonalFalse() {
        Pseudonymizer p = new Pseudonymizer();
        String input = "Email ada@example.com with key sk" + "-abc1234567890defghijklmn.";
        Pseudonymizer.Sealed sealed = p.seal(input, false);
        equal(1, sealed.secretsSealed(), "secret sealed");
        equal(0, sealed.personalSealed(), "email left intact when includePersonal=false");
        isTrue(sealed.text().contains("ada@example.com"), "email kept");
        isTrue(sealed.text().contains("<API_KEY_1>"), "secret sealed");
    }
}

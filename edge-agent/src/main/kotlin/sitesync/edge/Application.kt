package sitesync.edge

import io.micronaut.runtime.Micronaut.run

fun main(args: Array<String>) {
	// Enrolment with the key in a TPM (SPEC 6.1) runs once, without the application.
	if (args.firstOrNull() == "enrol-tpm") return TpmEnrolment.main(args.drop(1))
	run(*args)
}

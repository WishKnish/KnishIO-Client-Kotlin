@file:JvmName("ProposalOutcome")

package wishKnish.knishIO.client.data

/** What the validator knows about one signed molecule. */
enum class ProposalStatus {
  ACCEPTED,
  REJECTED,

  /** The validator stored the molecule and has not decided yet: ask again later. */
  PENDING,

  /** No validator answer settles it. It is not a rejection and does not permit signing again. */
  UNKNOWN
}

/**
 * The answer of `KnishIOClient.resolveOutcome`.
 *
 * @property status the outcome of the molecule
 * @property reason the validator's reason, or why the outcome could not be established
 */
data class ProposalOutcome @JvmOverloads constructor(
  val status: ProposalStatus,
  val reason: String? = null
)

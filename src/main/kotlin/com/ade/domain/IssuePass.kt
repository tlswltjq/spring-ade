package com.ade.domain

// 이슈마다 GitHub를 부르는 일을 한 번씩 한다. 하나를 하지 못해도 나머지를 한다. 하지 못한 것은 onFailure에 알리고 다음 회차에 다시 한다.
// 호출 한도에 걸렸거나 연결되지 않는 일이 MAX_OUTAGES번 이어지면 나머지도 될 리가 없으므로 GitHubUnavailableException으로 그만둔다.
fun <T> forEachIssue(items: Collection<T>, onFailure: (T, Exception) -> Unit, action: (T) -> Unit) {
    var outages = 0
    items.forEach { item ->
        try {
            action(item)
            outages = 0
        } catch (e: Exception) {
            rethrowIfInterrupted(e)
            if (e is GitHubUnavailableException && (e.retryAfter != null || ++outages == MAX_OUTAGES)) throw e
            onFailure(item, e)
        }
    }
}

private const val MAX_OUTAGES = 3

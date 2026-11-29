"""Shared provider exception types for Órbita IDE."""


class ProviderError(RuntimeError):
    pass


class ProviderQuotaError(ProviderError):
    """The model rejected the request for quota before producing output."""


class ProviderUncertainQuotaError(ProviderError):
    """Quota was reported after a model response had already started."""

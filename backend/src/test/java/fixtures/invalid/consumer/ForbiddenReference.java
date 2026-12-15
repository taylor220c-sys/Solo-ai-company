package fixtures.invalid.consumer;

import fixtures.invalid.provider.internal.InternalType;

record ForbiddenReference(InternalType target) {}

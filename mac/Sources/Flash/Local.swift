import SwiftUI

// SwiftUI's @State is a compiler macro on newer SDKs, and its plugin only ships with full Xcode.
// This does the same job with plain property wrappers, so the Command Line Tools are enough.
final class LocalBox<T>: ObservableObject {
    @Published var value: T
    init(_ value: T) { self.value = value }
}

@propertyWrapper
struct Local<T>: DynamicProperty {
    @StateObject private var box: LocalBox<T>

    init(wrappedValue: T) {
        _box = StateObject(wrappedValue: LocalBox(wrappedValue))
    }

    var wrappedValue: T {
        get { box.value }
        nonmutating set { box.value = newValue }
    }

    var projectedValue: Binding<T> {
        Binding(get: { box.value }, set: { box.value = $0 })
    }
}
